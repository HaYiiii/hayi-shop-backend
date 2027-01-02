package vn.hayi.shop.order.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Embeddable;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;

import org.hibernate.annotations.BatchSize;

import vn.hayi.shop.shared.id.UuidV7;

/**
 * A Promotion as the Order applied it (ERD 07, Promotion §10.9): its name, scope, amount, the rule as it was and its
 * split over the items. Immutable: a Promotion edited later never changes an Order, and Report never re-runs one.
 */
@Entity
@Table(name = "ord_order_discount")
public class OrderDiscount {

	@Id
	private UUID id;

	private UUID promotionId;

	private UUID couponCodeId;

	private String promotionNameSnapshot;

	private String discountScope;

	private String benefitType;

	private long amount;

	/** JSON, written as text: MySQL checks it. */
	private String promotionSnapshot;

	@ElementCollection(fetch = FetchType.EAGER)
	@CollectionTable(name = "ord_order_discount_allocation",
			joinColumns = @JoinColumn(name = "order_discount_id"))
	@BatchSize(size = 100)
	private List<Allocation> allocations = new ArrayList<>();

	protected OrderDiscount() {
	}

	/** One item's share. */
	@Embeddable
	public record Allocation(@Column(name = "order_item_id") UUID orderItemId, @Column(name = "amount") long amount) {
	}

	/**
	 * @param scope {@code PRODUCT} (a PRODUCT or CATEGORY Promotion) or {@code ORDER}
	 * @param byItem what it takes off each Order item; items it does not touch are left out
	 */
	public static OrderDiscount of(UUID promotionId, UUID couponCodeId, String name, String scope, String benefitType,
			long amount, String snapshot, Map<UUID, Long> byItem) {
		OrderDiscount discount = new OrderDiscount();
		discount.id = UuidV7.generate();
		discount.promotionId = promotionId;
		discount.couponCodeId = couponCodeId;
		discount.promotionNameSnapshot = name;
		discount.discountScope = scope;
		discount.benefitType = benefitType;
		discount.amount = amount;
		discount.promotionSnapshot = snapshot;
		byItem.forEach((item, share) -> {
			if (share > 0) {
				discount.allocations.add(new Allocation(item, share));
			}
		});
		return discount;
	}

	public UUID getPromotionId() {
		return this.promotionId;
	}

	public String getPromotionName() {
		return this.promotionNameSnapshot;
	}

	public String getScope() {
		return this.discountScope;
	}

	public long getAmount() {
		return this.amount;
	}

	public List<Allocation> getAllocations() {
		return List.copyOf(this.allocations);
	}

}
