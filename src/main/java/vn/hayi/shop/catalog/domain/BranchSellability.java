package vn.hayi.shop.catalog.domain;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import vn.hayi.shop.shared.time.BranchTime;

/**
 * Whether and how a Product is offered at one Branch, as customers see it (Catalog §5.6, Decision F, AH1–AH3). Pure:
 * the caller loads the Product, its listing there, its attached groups and the Branch's option overrides.
 * @param availability {@code PAUSED} > {@code SOLD_OUT} > {@code OUTSIDE_SELLING_HOURS} > {@code AVAILABLE} (AK3)
 * @param fromPrice the lowest effective price of the sizes on offer, preferring the {@code AVAILABLE} ones
 * @param outsideSellingHours outside the selling schedule at the time asked, whatever else holds (AK4)
 */
public record BranchSellability(AvailabilityState availability, long fromPrice, boolean outsideSellingHours) {

	private static final Set<AvailabilityState> STOPPED = EnumSet.of(AvailabilityState.SOLD_OUT,
			AvailabilityState.PAUSED);

	/**
	 * Empty when the Product is not on the menu: not {@code ACTIVE}, no listing or off sale, or every {@code ACTIVE}
	 * Variant off sale at the Branch (AH1).
	 * @param groups the option groups attached to {@code product}, by id
	 * @param optionStates the Branch's state of each option item that has an override there
	 * @param at the local date and time the order would be fulfilled (Decision AK2)
	 */
	public static Optional<BranchSellability> of(Product product, BranchProductListing listing,
			Map<UUID, OptionGroup> groups, Map<UUID, AvailabilityState> optionStates, LocalDateTime at) {
		Instant pickupAt = pickupInstant(at);
		List<Offered> offered = offered(product, listing, pickupAt);
		if (offered.isEmpty()) {
			return Optional.empty();
		}
		List<Offered> available = offered.stream().filter(size -> size.state == AvailabilityState.AVAILABLE).toList();
		long fromPrice = (available.isEmpty() ? offered : available).stream()
			.mapToLong(Offered::price)
			.min()
			.orElseThrow();
		boolean outside = !product.isOnSaleAt(at.toLocalDate(), at.toLocalTime());
		AvailabilityState state = availability(product, listing.availabilityAt(pickupAt), available, groups,
				optionStates);
		return Optional.of(new BranchSellability(
				(outside && state == AvailabilityState.AVAILABLE) ? AvailabilityState.OUTSIDE_SELLING_HOURS : state,
				fromPrice, outside));
	}

	/** Why a Product on the menu cannot be sold although its own listing is not stopped (Decision F, AH3). */
	public enum DerivedCause {

		/** Every size on offer is {@code SOLD_OUT} or {@code PAUSED}. */
		ALL_VARIANTS_UNAVAILABLE,
		/** A required option group has too few sellable items, or was archived. */
		REQUIRED_OPTION_GROUP_UNSATISFIABLE

	}

	/**
	 * Why a Product on the menu (AH1) is sold out indirectly, as the Sold-out workspace reports it (API 08 §3): empty
	 * when it is not on the menu, its own listing is {@code SOLD_OUT} / {@code PAUSED}, or it can be sold. Same rule as
	 * {@link #of}.
	 */
	public static Optional<DerivedCause> derivedCause(Product product, BranchProductListing listing,
			Map<UUID, OptionGroup> groups, Map<UUID, AvailabilityState> optionStates) {
		List<Offered> offered = offered(product, listing, null);
		if (offered.isEmpty() || STOPPED.contains(listing.getAvailabilityState())) {
			return Optional.empty();
		}
		return cause(product, offered.stream().filter(size -> size.state == AvailabilityState.AVAILABLE).toList(),
				groups, optionStates);
	}

	/** The Branch-local fulfilment time as an instant, to compare with {@code soldOutUntil} (Decision BN1). */
	static Instant pickupInstant(LocalDateTime at) {
		return at.atZone(BranchTime.DEFAULT_ZONE).toInstant();
	}

	/**
	 * The {@code ACTIVE} sizes on offer at the Branch, each in its state for a pickup at {@code pickupAt}
	 * ({@code null}: the stored state); none when the Product is not on the menu (AH1).
	 */
	private static List<Offered> offered(Product product, BranchProductListing listing, Instant pickupAt) {
		if (product.getStatus() != ProductStatus.ACTIVE || listing == null
				|| listing.getAvailabilityState() == AvailabilityState.NOT_AVAILABLE) {
			return List.of();
		}
		return product.getVariants()
			.stream()
			.filter(variant -> variant.getStatus() == VariantStatus.ACTIVE)
			.map(variant -> {
				Optional<BranchVariantListing> override = listing.variant(variant.getId());
				AvailabilityState state = override.map(size -> size.availabilityAt(pickupAt))
					.orElse(AvailabilityState.AVAILABLE);
				Long price = override.map(BranchVariantListing::price).orElse(null);
				return new Offered(state, (price != null) ? price : variant.getBasePrice());
			})
			.filter(size -> size.state != AvailabilityState.NOT_AVAILABLE)
			.toList();
	}

	/** @param listingState the Product listing's state for the pickup (BN1) */
	private static AvailabilityState availability(Product product, AvailabilityState listingState,
			List<Offered> available, Map<UUID, OptionGroup> groups, Map<UUID, AvailabilityState> optionStates) {
		if (STOPPED.contains(listingState)) {
			return listingState;
		}
		return cause(product, available, groups, optionStates).isPresent() ? AvailabilityState.SOLD_OUT
				: AvailabilityState.AVAILABLE;
	}

	private static Optional<DerivedCause> cause(Product product, List<Offered> available,
			Map<UUID, OptionGroup> groups, Map<UUID, AvailabilityState> optionStates) {
		if (available.isEmpty()) {
			return Optional.of(DerivedCause.ALL_VARIANTS_UNAVAILABLE);
		}
		Set<UUID> hidden = product.getOptionItemOverrides()
			.stream()
			.filter(ProductOptionItemOverride::isHidden)
			.map(ProductOptionItemOverride::optionItemId)
			.collect(Collectors.toSet());
		for (ProductOptionGroupConfig config : product.getOptionGroups()) {
			OptionGroup group = groups.get(config.optionGroupId());
			if (group != null && !requiredGroupSatisfied(config, group, hidden, optionStates)) {
				return Optional.of(DerivedCause.REQUIRED_OPTION_GROUP_UNSATISFIABLE);
			}
		}
		return Optional.empty();
	}

	/** An optional group never blocks; a required one needs enough sellable items, and is unsatisfied once archived. */
	static boolean requiredGroupSatisfied(ProductOptionGroupConfig config, OptionGroup group, Set<UUID> hidden,
			Map<UUID, AvailabilityState> optionStates) {
		int min = config.effectiveMin(group);
		if (min <= 0) {
			return true;
		}
		if (group.getStatus() != OptionStatus.ACTIVE) {
			return false;
		}
		long sellable = group.getItems()
			.stream()
			.filter(item -> item.getStatus() == OptionStatus.ACTIVE && !hidden.contains(item.getId()))
			.filter(item -> optionStates.getOrDefault(item.getId(), AvailabilityState.AVAILABLE)
					== AvailabilityState.AVAILABLE)
			.count();
		return sellable >= min;
	}

	private record Offered(AvailabilityState state, long price) {
	}

}
