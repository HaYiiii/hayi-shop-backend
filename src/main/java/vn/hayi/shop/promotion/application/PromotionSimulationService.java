package vn.hayi.shop.promotion.application;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.catalog.api.CatalogSelectionResolver;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver.ResolvedLine;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver.SelectionRequest;
import vn.hayi.shop.promotion.api.PromotionPricing;
import vn.hayi.shop.shared.id.UuidV7;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * {@code POST /promotions/simulate} (API 11 §1.1): a basket priced by the Catalog at the slot start, then through
 * {@link PromotionPricing} exactly as the checkout preview does, so both give the same result. Reads only (BT4).
 */
@Service
public class PromotionSimulationService {

	private final CatalogSelectionResolver resolver;

	private final PromotionPricing pricing;

	private final Clock clock;

	PromotionSimulationService(CatalogSelectionResolver resolver, PromotionPricing pricing, Clock clock) {
		this.resolver = resolver;
		this.pricing = pricing;
		this.clock = clock;
	}

	/**
	 * @param orderType {@code INDIVIDUAL} or {@code GROUP}
	 * @param at when the order would be placed; {@code null} → now (Decision BU1)
	 */
	public record Request(UUID branchId, List<Item> lines, LocalDate requestedDate, LocalTime slotStart,
			String orderType, UUID customerId, String couponCode, Instant at) {

		public Request {
			lines = List.copyOf(lines);
		}

	}

	public record Item(UUID productId, UUID variantId, List<UUID> optionItemIds, int quantity) {

		public Item {
			optionItemIds = (optionItemIds != null) ? List.copyOf(optionItemIds) : List.of();
		}

	}

	/** Amounts are {@code null} when the Catalog cannot price the line; it then takes no Promotion. */
	public record Line(int index, UUID productId, int quantity, Long unitPrice, Long grossLineTotal,
			Long productDiscountAmount, Long orderDiscountAllocated, Long netLineTotal, List<String> issues) {
	}

	public record Simulation(List<Line> lines, PromotionPricing.Result result, long grossProductSubtotal) {

		public long total() {
			return this.grossProductSubtotal - this.result.productDiscountTotal() - this.result.orderDiscountTotal();
		}

	}

	/** @throws vn.hayi.shop.shared.error.DomainException {@code BRANCH_NOT_FOUND} unless the Branch is active */
	@Transactional(readOnly = true)
	public Simulation simulate(Request request) {
		Instant slot = ZonedDateTime.of(request.requestedDate(), request.slotStart(), BranchTime.DEFAULT_ZONE)
			.toInstant();
		Instant orderedAt = (request.at() != null) ? request.at() : this.clock.instant();
		List<SelectionRequest> selections = new ArrayList<>();
		List<UUID> refs = new ArrayList<>();
		for (Item item : request.lines()) {
			UUID ref = UuidV7.generate();
			refs.add(ref);
			selections.add(new SelectionRequest(ref.toString(), item.productId(), item.variantId(),
					item.optionItemIds(), item.quantity()));
		}
		List<ResolvedLine> resolved = this.resolver.resolve(request.branchId(), selections, slot).lines();
		Map<String, ResolvedLine> byRef = new HashMap<>();
		resolved.forEach(line -> byRef.put(line.ref(), line));

		List<PromotionPricing.Line> priced = new ArrayList<>();
		long gross = 0;
		for (int i = 0; i < refs.size(); i++) {
			ResolvedLine line = byRef.get(refs.get(i).toString());
			if (line != null && line.lineTotal() != null) {
				Item item = request.lines().get(i);
				priced.add(new PromotionPricing.Line(refs.get(i), item.productId(), item.quantity(), line.unitPrice(),
						line.lineTotal()));
				gross += line.lineTotal();
			}
		}
		PromotionPricing.Result result = this.pricing.price(new PromotionPricing.Basket(request.branchId(),
				request.customerId(), orderedAt, slot, "PICKUP", request.orderType(), priced, request.couponCode()));

		List<Line> lines = new ArrayList<>();
		for (int i = 0; i < refs.size(); i++) {
			Item item = request.lines().get(i);
			ResolvedLine line = byRef.get(refs.get(i).toString());
			List<String> issues = (line != null) ? line.issues().stream().map(issue -> issue.code().name()).toList()
					: List.of();
			if (line == null || line.lineTotal() == null) {
				lines.add(new Line(i, item.productId(), item.quantity(), null, null, null, null, null, issues));
				continue;
			}
			long product = result.productDiscountByRef().getOrDefault(refs.get(i), 0L);
			long order = result.orderDiscountByRef().getOrDefault(refs.get(i), 0L);
			lines.add(new Line(i, item.productId(), item.quantity(), line.unitPrice(), line.lineTotal(), product, order,
					line.lineTotal() - product - order, issues));
		}
		return new Simulation(List.copyOf(lines), result, gross);
	}

}
