package vn.hayi.shop.catalog.application;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.audit.api.AuditEntry;
import vn.hayi.shop.audit.api.AuditRecorder;
import vn.hayi.shop.audit.api.AuditSource;
import vn.hayi.shop.branch.api.BranchDirectory;
import vn.hayi.shop.catalog.domain.AvailabilityState;
import vn.hayi.shop.catalog.domain.BranchListingRepository;
import vn.hayi.shop.catalog.domain.BranchOptionItemListing;
import vn.hayi.shop.catalog.domain.BranchOptionItemListingRepository;
import vn.hayi.shop.catalog.domain.BranchProductListing;
import vn.hayi.shop.catalog.domain.BranchSellability;
import vn.hayi.shop.catalog.domain.BranchVariantListing;
import vn.hayi.shop.catalog.domain.CatalogErrorCode;
import vn.hayi.shop.catalog.domain.OptionGroup;
import vn.hayi.shop.catalog.domain.OptionGroupRepository;
import vn.hayi.shop.catalog.domain.OptionItem;
import vn.hayi.shop.catalog.domain.OptionStatus;
import vn.hayi.shop.catalog.domain.Product;
import vn.hayi.shop.catalog.domain.ProductOptionGroupConfig;
import vn.hayi.shop.catalog.domain.ProductRepository;
import vn.hayi.shop.catalog.domain.ProductStatus;
import vn.hayi.shop.catalog.domain.SoldOutAction;
import vn.hayi.shop.catalog.domain.SoldOutState;
import vn.hayi.shop.catalog.domain.VariantStatus;
import vn.hayi.shop.platform.outbox.OutboxWriter;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.error.RuleViolationsException;

/**
 * The Sold-out workspace actions of a Branch (API 08 §3, Staff Ops §16.7, Decision F, AD5, AH3, BE #215): Staff stop or
 * reopen a Product, a size or an option there. A change is audited and written to the Outbox ({@code SoldOutChanged},
 * turned into {@code soldout.changed} by {@link SoldOutRealtime}) in the same transaction; the menu, the detail and the
 * cart read the new state at once.
 */
@Service
public class SoldOutService {

	/** The Outbox event of a change; its aggregate is the Product listing or the option item. */
	static final String SOLD_OUT_CHANGED = "SoldOutChanged";

	private final BranchListingRepository listings;

	private final BranchOptionItemListingRepository optionListings;

	private final ProductRepository products;

	private final OptionGroupRepository optionGroups;

	private final BranchDirectory branches;

	private final AuditRecorder audit;

	private final OutboxWriter outbox;

	private final Clock clock;

	SoldOutService(BranchListingRepository listings, BranchOptionItemListingRepository optionListings,
			ProductRepository products, OptionGroupRepository optionGroups, BranchDirectory branches,
			AuditRecorder audit, OutboxWriter outbox, Clock clock) {
		this.listings = listings;
		this.optionListings = optionListings;
		this.products = products;
		this.optionGroups = optionGroups;
		this.branches = branches;
		this.audit = audit;
		this.outbox = outbox;
		this.clock = clock;
	}

	/** What to do and to which target; {@code productId} names the Product of a {@code VARIANT}. */
	public record Command(String action, String targetType, UUID targetId, UUID productId, String reason,
			Instant until) {
	}

	/**
	 * The target after the action and the Products on the menu it made unsellable indirectly (AH3).
	 * @param heldState {@code SOLD_OUT} / {@code PAUSED} held while off sale (AD5), else {@code null}
	 * @param stockShortage Inventory's stock-shortage signal is set
	 */
	public record Result(String targetType, UUID targetId, UUID productId, String state, String heldState,
			Instant soldOutUntil, String reason, boolean stockShortage, Instant changedAt, UUID changedByUserId,
			List<AffectedProduct> affectedProducts) {

		static Result of(String targetType, UUID targetId, UUID productId, SoldOutState state,
				List<AffectedProduct> affectedProducts) {
			return new Result(targetType, targetId, productId, state.state().name(),
					(state.heldState() != null) ? state.heldState().name() : null, state.soldOutUntil(), state.reason(),
					state.stockShortageSince() != null, state.changedAt(), state.changedByUserId(), affectedProducts);
		}

	}

	public record AffectedProduct(UUID productId, String name, String cause) {
	}

	/**
	 * Runs the action at the Branch; nothing changed → nothing written.
	 * @throws DomainException {@code BRANCH_NOT_FOUND}, {@code BRANCH_INVALID_TRANSITION} ({@code CLOSED}),
	 * {@code SOLD_OUT_TARGET_INVALID} (also {@code EXTEND} of a target not sold out until a time),
	 * {@code SOLD_OUT_UNTIL_IN_PAST}; {@code VALIDATION_FAILED} for a {@code VARIANT} without {@code productId}, or
	 * {@code until} missing on {@code SOLD_OUT_UNTIL} / {@code EXTEND}, sent with another action or past what the
	 * column holds
	 */
	@Transactional
	public Result act(UUID branchId, Command command, CatalogClient client) {
		SoldOutAction action = SoldOutAction.valueOf(command.action());
		if (action.timed() != (command.until() != null)) {
			throw untilViolation(action.timed() ? "REQUIRED" : "NOT_ALLOWED");
		}
		if (command.until() != null && command.until().isAfter(LATEST_UNTIL)) {
			throw untilViolation("OUT_OF_RANGE");
		}
		this.branches.requireConfigurable(branchId);
		return switch (command.targetType()) {
			case "PRODUCT" -> product(branchId, action, command, client);
			case "VARIANT" -> variant(branchId, action, command, client);
			case "OPTION_ITEM" -> optionItem(branchId, action, command, client);
			default -> throw new IllegalArgumentException("Unknown target type " + command.targetType());
		};
	}

	private Result product(UUID branchId, SoldOutAction action, Command command, CatalogClient client) {
		Product product = sellable(command.targetId());
		BranchProductListing listing = listingOf(branchId, product.getId());
		Instant now = this.clock.instant();
		SoldOutState before = listing.mark(action, command.reason(), command.until(), client.actor().actorUserId(), now);
		SoldOutState after = listing.soldOutState();
		if (!after.equals(before)) {
			listing = this.listings.saveAndFlush(listing);
			changed(client, action, branchId, "PRODUCT", product.getId(), null, "BRANCH_PRODUCT_LISTING",
					listing.getId(), before, after);
		}
		return Result.of("PRODUCT", product.getId(), null, after, List.of());
	}

	private Result variant(UUID branchId, SoldOutAction action, Command command, CatalogClient client) {
		if (command.productId() == null) {
			throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
					List.of(new RuleViolationsException.Violation("target.productId", "REQUIRED")));
		}
		Product product = sellable(command.productId());
		UUID variantId = command.targetId();
		boolean ofProduct = product.getVariants()
			.stream()
			.anyMatch(v -> v.getId().equals(variantId) && v.getStatus() != VariantStatus.ARCHIVED);
		if (!ofProduct) {
			throw invalid("Variant " + variantId + " is not a non-archived Variant of Product " + product.getId());
		}
		BranchProductListing listing = listingOf(branchId, product.getId());
		Instant now = this.clock.instant();
		SoldOutState before = listing.markVariant(variantId, action, command.reason(), command.until(),
				client.actor().actorUserId(), now);
		// no override and nothing to change (a reopen of an inherited size): nothing was created
		SoldOutState after = listing.variant(variantId).map(BranchVariantListing::soldOutState).orElse(before);
		if (!after.equals(before)) {
			listing = this.listings.saveAndFlush(listing);
			changed(client, action, branchId, "VARIANT", variantId, product.getId(), "BRANCH_PRODUCT_LISTING",
					listing.getId(), before, after);
		}
		return Result.of("VARIANT", variantId, product.getId(), after, affected(branchId, List.of(product)));
	}

	private Result optionItem(UUID branchId, SoldOutAction action, Command command, CatalogClient client) {
		UUID itemId = command.targetId();
		OptionGroup group = this.optionGroups.findByItemId(itemId)
			.orElseThrow(() -> invalid("No option item " + itemId));
		OptionItem item = group.getItems().stream().filter(i -> i.getId().equals(itemId)).findFirst().orElseThrow();
		if (group.getStatus() == OptionStatus.ARCHIVED || item.getStatus() == OptionStatus.ARCHIVED) {
			throw invalid("Option item " + itemId + " or its group is archived");
		}
		Instant now = this.clock.instant();
		Optional<BranchOptionItemListing> existing = this.optionListings
			.findById(new BranchOptionItemListing.Key(branchId, itemId));
		BranchOptionItemListing listing = existing.orElseGet(() -> BranchOptionItemListing.create(branchId, itemId, now));
		SoldOutState before = listing.mark(action, command.reason(), command.until(), client.actor().actorUserId(), now);
		SoldOutState after = listing.soldOutState();
		if (!after.equals(before)) {
			saveOption(listing);
			changed(client, action, branchId, "OPTION_ITEM", itemId, null, "BRANCH_OPTION_ITEM_LISTING", itemId, before,
					after);
		}
		return Result.of("OPTION_ITEM", itemId, null, after,
				affected(branchId, this.products.findActiveByOptionGroupId(group.getId())));
	}

	/** A Product the workspace can act on: it exists and is not archived. */
	private Product sellable(UUID productId) {
		Product product = this.products.findById(productId).orElseThrow(() -> invalid("No Product " + productId));
		if (product.getStatus() == ProductStatus.ARCHIVED) {
			throw invalid("Product " + productId + " is archived");
		}
		return product;
	}

	private BranchProductListing listingOf(UUID branchId, UUID productId) {
		return this.listings.findByBranchIdAndProductId(branchId, productId)
			.orElseThrow(() -> invalid("Product " + productId + " is not listed at Branch " + branchId));
	}

	private void saveOption(BranchOptionItemListing listing) {
		try {
			this.optionListings.saveAndFlush(listing);
		}
		catch (DataIntegrityViolationException ex) {
			// Two first stops of one (branch, item): the later one loses on the primary key.
			String message = NestedExceptionUtils.getMostSpecificCause(ex).getMessage();
			if (message != null && message.contains("Duplicate entry")) {
				throw new DomainException(CommonErrorCode.CONCURRENT_MODIFICATION, "Concurrent first change of option item "
						+ listing.getOptionItemId() + " at " + listing.getBranchId());
			}
			throw ex;
		}
	}

	/**
	 * The given Products that are on the menu here and that nothing but sizes or options stops (AH3), with why. Reads
	 * the Branch's option states after the change.
	 */
	private List<AffectedProduct> affected(UUID branchId, List<Product> candidates) {
		if (candidates.isEmpty()) {
			return List.of();
		}
		Map<UUID, BranchProductListing> byProduct = this.listings
			.findByBranchIdAndProductIdIn(branchId, candidates.stream().map(Product::getId).toList())
			.stream()
			.collect(Collectors.toMap(BranchProductListing::getProductId, Function.identity()));
		Map<UUID, OptionGroup> groups = this.optionGroups
			.findByIdIn(candidates.stream()
				.flatMap(p -> p.getOptionGroups().stream())
				.map(ProductOptionGroupConfig::optionGroupId)
				.distinct()
				.toList())
			.stream()
			.collect(Collectors.toMap(OptionGroup::getId, Function.identity()));
		Map<UUID, AvailabilityState> optionStates = this.optionListings.findByIdBranchId(branchId)
			.stream()
			.collect(Collectors.toMap(BranchOptionItemListing::getOptionItemId,
					BranchOptionItemListing::getAvailabilityState));
		List<AffectedProduct> affected = new ArrayList<>();
		for (Product product : candidates) {
			BranchProductListing listing = byProduct.get(product.getId());
			if (listing != null) {
				BranchSellability.derivedCause(product, listing, groups, optionStates)
					.ifPresent(cause -> affected.add(new AffectedProduct(product.getId(), product.getName(), cause.name())));
			}
		}
		return affected;
	}

	private void changed(CatalogClient client, SoldOutAction action, UUID branchId, String targetType, UUID targetId,
			UUID productId, String entityType, UUID entityId, SoldOutState before, SoldOutState after) {
		AuditEntry entry = AuditEntry.of(client.actor(), AuditSource.BACKOFFICE_WEB, "SOLD_OUT_ACTION", entityType,
				entityId)
			.withClient(client.ipAddress(), client.userAgent());
		record(entry, action.name(), branchId, targetType, targetId, productId, entityType, entityId, before, after);
	}

	/**
	 * The Audit (old/new values, {@code action} in the new one) and the Outbox {@code SoldOutChanged} of one change, in
	 * the caller's transaction; shared with the reopen job.
	 */
	void record(AuditEntry entry, String action, UUID branchId, String targetType, UUID targetId, UUID productId,
			String entityType, UUID entityId, SoldOutState before, SoldOutState after) {
		Map<String, Object> newValue = new LinkedHashMap<>();
		newValue.put("action", action);
		newValue.putAll(values(targetType, targetId, productId, after));
		this.audit.record(entry.withBranch(branchId)
			.withOldValue(values(targetType, targetId, productId, before))
			.withNewValue(newValue));
		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("branchId", branchId);
		payload.put("targetType", targetType);
		payload.put("targetId", targetId);
		payload.put("productId", productId);
		// the state goes out as it is at relay time (SoldOutRealtime, API 15 §4)
		this.outbox.append(SOLD_OUT_CHANGED, "catalog", entityType, entityId, payload);
	}

	private static Map<String, Object> values(String targetType, UUID targetId, UUID productId, SoldOutState state) {
		Map<String, Object> values = new LinkedHashMap<>();
		values.put("targetType", targetType);
		values.put("targetId", targetId);
		if (productId != null) {
			values.put("productId", productId);
		}
		values.put("state", state.state().name());
		values.put("heldState", (state.heldState() != null) ? state.heldState().name() : null);
		values.put("soldOutUntil", state.soldOutUntil());
		values.put("reason", state.reason());
		return values;
	}

	/** The last instant a MySQL {@code DATETIME(6)} column holds (UTC). */
	static final Instant LATEST_UNTIL = Instant.parse("9999-12-31T23:59:59.999999Z");

	private static RuleViolationsException untilViolation(String code) {
		return new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
				List.of(new RuleViolationsException.Violation("until", code)));
	}

	private static DomainException invalid(String message) {
		return new DomainException(CatalogErrorCode.SOLD_OUT_TARGET_INVALID, message);
	}

}
