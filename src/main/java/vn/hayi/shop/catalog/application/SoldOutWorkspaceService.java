package vn.hayi.shop.catalog.application;

import java.text.Collator;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.branch.api.BranchDirectory;
import vn.hayi.shop.catalog.domain.AvailabilityState;
import vn.hayi.shop.catalog.domain.BranchListingRepository;
import vn.hayi.shop.catalog.domain.BranchOptionItemListing;
import vn.hayi.shop.catalog.domain.BranchOptionItemListingRepository;
import vn.hayi.shop.catalog.domain.BranchProductListing;
import vn.hayi.shop.catalog.domain.BranchSellability;
import vn.hayi.shop.catalog.domain.BranchVariantListing;
import vn.hayi.shop.catalog.domain.OptionGroup;
import vn.hayi.shop.catalog.domain.OptionGroupRepository;
import vn.hayi.shop.catalog.domain.OptionItem;
import vn.hayi.shop.catalog.domain.OptionStatus;
import vn.hayi.shop.catalog.domain.Product;
import vn.hayi.shop.catalog.domain.ProductOptionGroupConfig;
import vn.hayi.shop.catalog.domain.ProductOptionItemOverride;
import vn.hayi.shop.catalog.domain.ProductRepository;
import vn.hayi.shop.catalog.domain.ProductStatus;
import vn.hayi.shop.catalog.domain.ProductVariant;
import vn.hayi.shop.catalog.domain.SoldOutState;
import vn.hayi.shop.catalog.domain.VariantStatus;
import vn.hayi.shop.staff.api.StaffProfiles;

/**
 * Reads the Sold-out workspace of a Branch (API 08 §3 "Quy tắc đọc", Staff Ops §16.7, Decision F, AH3, BE #216):
 * what is itself sold out or paused there at each level, and the Products on sale that sizes or options leave
 * unsellable. A fixed number of queries, whatever the number of stops.
 */
@Service
public class SoldOutWorkspaceService {

	private static final Collator VIETNAMESE = Collator.getInstance(Locale.forLanguageTag("vi"));

	private final BranchDirectory branches;

	private final BranchListingRepository listings;

	private final BranchOptionItemListingRepository optionListings;

	private final ProductRepository products;

	private final OptionGroupRepository optionGroups;

	private final StaffProfiles staff;

	SoldOutWorkspaceService(BranchDirectory branches, BranchListingRepository listings,
			BranchOptionItemListingRepository optionListings, ProductRepository products,
			OptionGroupRepository optionGroups, StaffProfiles staff) {
		this.branches = branches;
		this.listings = listings;
		this.optionListings = optionListings;
		this.products = products;
		this.optionGroups = optionGroups;
		this.staff = staff;
	}

	public record Workspace(List<StoppedProduct> products, List<StoppedVariant> variants,
			List<StoppedOptionItem> optionItems, List<SoldOutService.AffectedProduct> derivedUnavailableProducts) {
	}

	/** The stop as Staff see it; {@code changedBy} is the StaffProfile's full name, or {@code null}. */
	public record Stop(String state, Instant soldOutUntil, String reason, boolean stockShortage, Instant changedAt,
			UUID changedByUserId, String changedBy) {
	}

	public record StoppedProduct(UUID productId, String name, Stop stop) {
	}

	public record StoppedVariant(UUID productId, String productName, UUID variantId, String variantName, Stop stop) {
	}

	public record StoppedOptionItem(UUID optionItemId, String name, UUID optionGroupId, String optionGroupName,
			Stop stop, int affectedProductCount) {
	}

	/** @throws vn.hayi.shop.shared.error.DomainException {@code BRANCH_NOT_FOUND} */
	@Transactional(readOnly = true)
	public Workspace read(UUID branchId) {
		this.branches.requireExists(branchId);
		Map<UUID, BranchProductListing> onSale = this.listings
			.findByBranchIdAndAvailabilityStateNot(branchId, AvailabilityState.NOT_AVAILABLE)
			.stream()
			.collect(Collectors.toMap(BranchProductListing::getProductId, Function.identity()));
		List<Product> found = onSale.isEmpty() ? List.of()
				: this.products.findByIdIn(onSale.keySet())
					.stream()
					.filter(product -> product.getStatus() != ProductStatus.ARCHIVED)
					.toList();
		List<BranchOptionItemListing> options = this.optionListings.findByIdBranchId(branchId);
		Map<UUID, AvailabilityState> optionStates = new HashMap<>();
		options.forEach(option -> optionStates.put(option.getOptionItemId(), option.getAvailabilityState()));
		List<BranchOptionItemListing> stoppedOptions = options.stream()
			.filter(option -> option.getAvailabilityState().isManualStop())
			.toList();
		Map<UUID, OptionGroup> groups = groups(found, stoppedOptions);

		// What is stopped is decided once; names are read after, in one batch.
		List<Product> stoppedProductList = new ArrayList<>();
		List<StoppedSize> stoppedSizes = new ArrayList<>();
		List<SoldOutService.AffectedProduct> derived = new ArrayList<>();
		for (Product product : found) {
			BranchProductListing listing = onSale.get(product.getId());
			if (listing.getAvailabilityState().isManualStop()) {
				stoppedProductList.add(product);
			}
			Map<UUID, ProductVariant> variants = product.getVariants()
				.stream()
				.collect(Collectors.toMap(ProductVariant::getId, Function.identity()));
			for (BranchVariantListing override : listing.getVariants()) {
				ProductVariant variant = variants.get(override.variantId());
				if (override.availabilityState().isManualStop() && variant != null
						&& variant.getStatus() != VariantStatus.ARCHIVED) {
					stoppedSizes.add(new StoppedSize(product, variant, override.soldOutState()));
				}
			}
			BranchSellability.derivedCause(product, listing, groups, optionStates)
				.ifPresent(cause -> derived
					.add(new SoldOutService.AffectedProduct(product.getId(), product.getName(), cause.name())));
		}
		List<SoldOutState> stops = new ArrayList<>();
		stoppedProductList.forEach(product -> stops.add(onSale.get(product.getId()).soldOutState()));
		stoppedSizes.forEach(size -> stops.add(size.state()));
		stoppedOptions.forEach(option -> stops.add(option.soldOutState()));
		Map<UUID, String> names = this.staff.fullNames(stops.stream()
			.map(SoldOutState::changedByUserId)
			.filter(java.util.Objects::nonNull)
			.collect(Collectors.toSet()));

		List<StoppedProduct> stoppedProducts = stoppedProductList.stream()
			.map(product -> new StoppedProduct(product.getId(), product.getName(),
					stop(onSale.get(product.getId()).soldOutState(), names)))
			.collect(Collectors.toCollection(ArrayList::new));
		List<StoppedVariant> stoppedVariants = stoppedSizes.stream()
			.map(size -> new StoppedVariant(size.product().getId(), size.product().getName(), size.variant().getId(),
					size.variant().getName(), stop(size.state(), names)))
			.collect(Collectors.toCollection(ArrayList::new));

		List<StoppedOptionItem> stoppedItems = new ArrayList<>();
		for (BranchOptionItemListing option : stoppedOptions) {
			OptionGroup group = groupOf(groups, option.getOptionItemId());
			if (group == null || group.getStatus() == OptionStatus.ARCHIVED) {
				continue;
			}
			OptionItem item = group.getItems()
				.stream()
				.filter(candidate -> candidate.getId().equals(option.getOptionItemId()))
				.findFirst()
				.orElseThrow();
			if (item.getStatus() == OptionStatus.ARCHIVED) {
				continue;
			}
			stoppedItems.add(new StoppedOptionItem(item.getId(), item.getName(), group.getId(), group.getName(),
					stop(option.soldOutState(), names), offering(found, group.getId(), item.getId())));
		}

		stoppedProducts.sort(Comparator.comparing(StoppedProduct::name, VIETNAMESE));
		stoppedVariants.sort(Comparator.comparing(StoppedVariant::productName, VIETNAMESE)
			.thenComparing(StoppedVariant::variantName, VIETNAMESE));
		stoppedItems.sort(Comparator.comparing(StoppedOptionItem::name, VIETNAMESE)
			.thenComparing(StoppedOptionItem::optionGroupName, VIETNAMESE));
		derived.sort(Comparator.comparing(SoldOutService.AffectedProduct::name, VIETNAMESE));
		return new Workspace(stoppedProducts, stoppedVariants, stoppedItems, derived);
	}

	/** The groups attached to the Products on sale, plus the groups of the stopped items: two reads at most. */
	private Map<UUID, OptionGroup> groups(List<Product> found, List<BranchOptionItemListing> stoppedOptions) {
		Map<UUID, OptionGroup> groups = new HashMap<>();
		Set<UUID> attached = found.stream()
			.flatMap(product -> product.getOptionGroups().stream())
			.map(ProductOptionGroupConfig::optionGroupId)
			.collect(Collectors.toSet());
		if (!attached.isEmpty()) {
			this.optionGroups.findByIdIn(attached).forEach(group -> groups.put(group.getId(), group));
		}
		Set<UUID> stoppedItems = stoppedOptions.stream()
			.map(BranchOptionItemListing::getOptionItemId)
			.collect(Collectors.toSet());
		boolean allKnown = stoppedItems.stream().allMatch(itemId -> groupOf(groups, itemId) != null);
		if (!stoppedItems.isEmpty() && !allKnown) {
			this.optionGroups.findByItemIdIn(stoppedItems).forEach(group -> groups.putIfAbsent(group.getId(), group));
		}
		return groups;
	}

	private static OptionGroup groupOf(Map<UUID, OptionGroup> groups, UUID itemId) {
		return groups.values()
			.stream()
			.filter(group -> group.getItems().stream().anyMatch(item -> item.getId().equals(itemId)))
			.findFirst()
			.orElse(null);
	}

	/** Products on sale here ({@code ACTIVE}) with the group attached and the item not hidden. */
	private static int offering(List<Product> found, UUID groupId, UUID itemId) {
		int count = 0;
		for (Product product : found) {
			boolean attached = product.getOptionGroups()
				.stream()
				.anyMatch(config -> config.optionGroupId().equals(groupId));
			Set<UUID> hidden = new HashSet<>();
			product.getOptionItemOverrides()
				.stream()
				.filter(ProductOptionItemOverride::isHidden)
				.forEach(override -> hidden.add(override.optionItemId()));
			if (product.getStatus() == ProductStatus.ACTIVE && attached && !hidden.contains(itemId)) {
				count++;
			}
		}
		return count;
	}

	private record StoppedSize(Product product, ProductVariant variant, SoldOutState state) {
	}

	private static Stop stop(SoldOutState state, Map<UUID, String> names) {
		return new Stop(state.state().name(), state.soldOutUntil(), state.reason(), state.stockShortageSince() != null,
				state.changedAt(), state.changedByUserId(),
				(state.changedByUserId() != null) ? names.get(state.changedByUserId()) : null);
	}

}
