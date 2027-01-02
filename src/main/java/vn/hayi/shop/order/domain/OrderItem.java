package vn.hayi.shop.order.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;

import org.hibernate.annotations.BatchSize;

import vn.hayi.shop.shared.id.UuidV7;

/**
 * One line of an Order with the full snapshot of what was sold (Order §7.8, ERD 07, Report §15.5): names, prices and
 * options as the Catalog resolved them at checkout. No lifecycle of its own; never changed after creation.
 */
@Entity
@Table(name = "ord_order_item")
public class OrderItem {

	@Id
	private UUID id;

	private int lineNo;

	private UUID productId;

	private UUID variantId;

	private String productNameSnapshot;

	private String variantNameSnapshot;

	private int quantity;

	private long unitBasePrice;

	private long unitOptionsPrice;

	private long unitPrice;

	private long grossLineTotal;

	private long productDiscountAmount;

	private long orderDiscountAllocated;

	private long netLineTotal;

	private String itemNote;

	private Instant createdAt;

	@OneToMany(cascade = CascadeType.ALL, orphanRemoval = true)
	@JoinColumn(name = "order_item_id", nullable = false, updatable = false)
	@BatchSize(size = 100)
	private List<OrderItemOption> options = new ArrayList<>();

	protected OrderItem() {
	}

	/**
	 * A line at {@code unitPrice} (base + options), no discount yet (S11).
	 * @param unitOptionsPrice the sum of the options' extra prices
	 */
	public static OrderItem of(int lineNo, UUID productId, UUID variantId, String productName, String variantName,
			int quantity, long unitPrice, long unitOptionsPrice, String note, List<OrderItemOption> options,
			Instant now) {
		OrderItem item = new OrderItem();
		item.id = UuidV7.generate();
		item.lineNo = lineNo;
		item.productId = productId;
		item.variantId = variantId;
		item.productNameSnapshot = productName;
		item.variantNameSnapshot = variantName;
		item.quantity = quantity;
		item.unitOptionsPrice = unitOptionsPrice;
		item.unitBasePrice = unitPrice - unitOptionsPrice;
		item.unitPrice = unitPrice;
		item.grossLineTotal = Math.multiplyExact(unitPrice, quantity);
		item.netLineTotal = item.grossLineTotal;
		item.itemNote = note;
		item.createdAt = now;
		item.options.addAll(options);
		return item;
	}

	/** What Promotions took off this line (BE #262); never below zero. */
	void discount(long productDiscount, long orderDiscount) {
		long net = this.grossLineTotal - productDiscount - orderDiscount;
		if (productDiscount < 0 || orderDiscount < 0 || net < 0) {
			throw new IllegalArgumentException("Discounts of " + productDiscount + " + " + orderDiscount
					+ " do not fit line " + this.lineNo + " of " + this.grossLineTotal);
		}
		this.productDiscountAmount = productDiscount;
		this.orderDiscountAllocated = orderDiscount;
		this.netLineTotal = net;
	}

	public UUID getId() {
		return this.id;
	}

	public int getLineNo() {
		return this.lineNo;
	}

	public String getProductName() {
		return this.productNameSnapshot;
	}

	public String getVariantName() {
		return this.variantNameSnapshot;
	}

	public int getQuantity() {
		return this.quantity;
	}

	public long getUnitPrice() {
		return this.unitPrice;
	}

	public long getGrossLineTotal() {
		return this.grossLineTotal;
	}

	public long getProductDiscountAmount() {
		return this.productDiscountAmount;
	}

	public long getOrderDiscountAllocated() {
		return this.orderDiscountAllocated;
	}

	public long getNetLineTotal() {
		return this.netLineTotal;
	}

	public String getNote() {
		return this.itemNote;
	}

	public List<OrderItemOption> getOptions() {
		return List.copyOf(this.options);
	}

}
