package vn.hayi.shop.order.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.persistence.Version;

import org.hibernate.annotations.BatchSize;
import org.hibernate.annotations.JdbcType;
import org.hibernate.type.descriptor.jdbc.LocalTimeJdbcType;
import org.springframework.data.domain.Persistable;

import vn.hayi.shop.shared.error.DomainException;

/**
 * A Customer's order at one Branch (Order §7.1–§7.5, ERD 07), created {@code PENDING} by Create Order (T1) with a full
 * snapshot of the items, prices, slot and recipient. The amounts never change after creation (amendments come in
 * Phase 2); the payment state lives in Payment.
 */
@Entity(name = "SalesOrder") // "Order" is a JPQL keyword
@Table(name = "ord_order")
public class Order implements Persistable<UUID> {

	@Id
	private UUID id;

	@Column(updatable = false)
	private String orderCode;

	@Column(updatable = false)
	private String orderType;

	@Column(updatable = false)
	private String source;

	@Column(updatable = false)
	private UUID customerId;

	@Column(updatable = false)
	private UUID branchId;

	@Enumerated(EnumType.STRING)
	private OrderStatus status;

	private String fulfillmentType;

	private String fulfillmentTiming;

	private LocalDate requestedDate;

	/** Wall-clock times: bound as {@code LocalTime}, never shifted by {@code hibernate.jdbc.time_zone}. */
	@JdbcType(LocalTimeJdbcType.class)
	@Column(name = "slot_start_time")
	private LocalTime slotStart;

	@JdbcType(LocalTimeJdbcType.class)
	@Column(name = "slot_end_time")
	private LocalTime slotEnd;

	private Instant requestedStartAt;

	private UUID capacityClaimId;

	private String recipientName;

	private String recipientPhone;

	private String customerNote;

	private long grossProductSubtotal;

	private long productDiscountTotal;

	private long orderDiscountTotal;

	private long deliveryFee;

	private long deliveryDiscountTotal;

	private long grandTotal;

	/** Decision BA1: slot start − the PICKUP cancel cutoff, fixed at creation; {@code null} = no cutoff. */
	private Instant selfCancelDeadline;

	private Instant cancelledAt;

	private String cancelReasonCode;

	private String cancelReasonText;

	private String cancelledByActorType;

	private UUID cancelledByUserId;

	private int currentRevisionNo;

	private Instant placedAt;

	private Instant createdAt;

	private Instant updatedAt;

	@Version
	private long version;

	@OneToMany(cascade = CascadeType.ALL, orphanRemoval = true)
	@JoinColumn(name = "order_id", nullable = false, updatable = false)
	@OrderBy("lineNo ASC")
	@BatchSize(size = 100)
	private List<OrderItem> items = new ArrayList<>();

	@OneToMany(cascade = CascadeType.ALL, orphanRemoval = true)
	@JoinColumn(name = "order_id", nullable = false, updatable = false)
	@OrderBy("occurredAt ASC")
	@BatchSize(size = 100)
	private List<OrderStatusChange> timeline = new ArrayList<>();

	@OneToMany(cascade = CascadeType.ALL, orphanRemoval = true)
	@JoinColumn(name = "order_id", nullable = false, updatable = false)
	@BatchSize(size = 100)
	private List<OrderDiscount> discounts = new ArrayList<>();

	private String couponCode;

	@Transient
	private boolean isNew;

	protected Order() {
	}

	/**
	 * Keeps what Promotions took off a new Order (BE #262, ERD 07): each line's product discount and share of the order
	 * discounts, one {@link OrderDiscount} per Promotion, the coupon used, and the totals that follow.
	 * @param lineDiscounts per item id: {product discount, order discount}
	 */
	public void applyDiscounts(Map<UUID, long[]> lineDiscounts, List<OrderDiscount> applied, String coupon) {
		if (!this.isNew) {
			throw new IllegalStateException("Discounts are set when the Order is placed");
		}
		for (OrderItem item : this.items) {
			long[] two = lineDiscounts.getOrDefault(item.getId(), new long[2]);
			item.discount(two[0], two[1]);
		}
		this.discounts.addAll(applied);
		this.couponCode = coupon;
		this.productDiscountTotal = this.items.stream().mapToLong(OrderItem::getProductDiscountAmount).sum();
		this.orderDiscountTotal = this.items.stream().mapToLong(OrderItem::getOrderDiscountAllocated).sum();
		this.grandTotal = this.grossProductSubtotal - this.productDiscountTotal - this.orderDiscountTotal;
	}

	public List<OrderDiscount> getDiscounts() {
		return List.copyOf(this.discounts);
	}

	public String getCouponCode() {
		return this.couponCode;
	}

	/**
	 * What a new PICKUP order is made of; amounts in VND.
	 * @param slotStart the claimed slot, Branch local time, with {@code requestedStartAt} its instant
	 */
	public record Placement(UUID orderId, String orderCode, UUID customerId, UUID branchId, LocalDate requestedDate,
			LocalTime slotStart, LocalTime slotEnd, Instant requestedStartAt, UUID capacityClaimId,
			String recipientName, String recipientPhone, String customerNote, List<OrderItem> items,
			Instant selfCancelDeadline) {
	}

	/**
	 * A {@code PENDING} order from the Customer's web checkout, its first timeline step written (Order §7.4). No
	 * discount or delivery fee yet (S11, PICKUP only): the grand total is the items' gross.
	 * @throws DomainException {@code CHECKOUT_BLOCKED} without items
	 */
	public static Order placePickup(Placement placement, UUID userId, Instant now) {
		return placePickup(placement, OrderSource.CUSTOMER_WEB, userId, now);
	}

	/**
	 * As {@link #placePickup(Placement, UUID, Instant)}, by whoever {@code source} says: the Customer on the web, or
	 * Staff placing it on the Customer's behalf (API 04 §3.5); the first timeline step names that user and persona.
	 */
	public static Order placePickup(Placement placement, OrderSource source, UUID userId, Instant now) {
		if (placement.items().isEmpty()) {
			throw new DomainException(OrderErrorCode.CHECKOUT_BLOCKED, "An Order needs at least one item");
		}
		Order order = new Order();
		order.id = placement.orderId();
		order.orderCode = placement.orderCode();
		order.orderType = "INDIVIDUAL";
		order.source = source.name();
		order.customerId = placement.customerId();
		order.branchId = placement.branchId();
		order.status = OrderStatus.PENDING;
		order.fulfillmentType = "PICKUP";
		order.fulfillmentTiming = "SCHEDULED";
		order.requestedDate = placement.requestedDate();
		order.slotStart = placement.slotStart();
		order.slotEnd = placement.slotEnd();
		order.requestedStartAt = placement.requestedStartAt();
		order.capacityClaimId = placement.capacityClaimId();
		order.recipientName = placement.recipientName();
		order.recipientPhone = placement.recipientPhone();
		order.customerNote = placement.customerNote();
		order.items.addAll(placement.items());
		order.grossProductSubtotal = order.items.stream().mapToLong(OrderItem::getGrossLineTotal).sum();
		order.grandTotal = order.grossProductSubtotal;
		order.selfCancelDeadline = placement.selfCancelDeadline();
		order.placedAt = now;
		order.createdAt = now;
		order.updatedAt = now;
		order.timeline
			.add(OrderStatusChange.byUser(null, OrderStatus.PENDING, "CreateOrder", userId, source.persona(), null,
					now));
		order.isNew = true;
		return order;
	}

	/**
	 * Order §7.6, Decision BA1: the Customer may cancel a {@code PENDING} order, or a {@code CONFIRMED} one before
	 * {@code selfCancelDeadline} ({@code null} = no cutoff); never once it is {@code PREPARING} or later.
	 */
	public boolean selfCancellable(Instant now) {
		return switch (this.status) {
			case PENDING -> true;
			case CONFIRMED -> this.selfCancelDeadline == null || now.isBefore(this.selfCancelDeadline);
			default -> false;
		};
	}

	/**
	 * The Customer cancels the whole order (Order §7.6, Decision BA2): only while {@link #selfCancellable(Instant)};
	 * the reason goes on the Order and its timeline step. Releasing the slot and the Payment is the caller's (T5).
	 * @param reasonCode {@code CHANGED_MIND} or {@code OTHER}
	 * @param reasonText optional, at most 500 characters
	 * @throws DomainException {@code ORDER_SELF_CANCEL_NOT_ALLOWED} once it is too late or already cancelled
	 */
	public void cancelByCustomer(String reasonCode, String reasonText, UUID userId, Instant now) {
		if (!selfCancellable(now)) {
			throw new DomainException(OrderErrorCode.ORDER_SELF_CANCEL_NOT_ALLOWED,
					"Order " + this.id + " is " + this.status + " and can no longer be cancelled by the Customer");
		}
		OrderStatus from = this.status;
		this.status = OrderStatus.CANCELLED;
		this.cancelledAt = now;
		this.cancelReasonCode = reasonCode;
		this.cancelReasonText = reasonText;
		this.cancelledByActorType = "USER";
		this.cancelledByUserId = userId;
		this.updatedAt = now;
		// The step keeps the code; the free text (≤ 500) is on the Order, the history column has no room for both.
		this.timeline.add(
				OrderStatusChange.byUser(from, OrderStatus.CANCELLED, "CancelOrder", userId, "CUSTOMER", reasonCode, now));
	}

	/** Staff confirm (API 04 §3.2): {@code PENDING} → {@code CONFIRMED}; the prepayment guard is the caller's. */
	public void confirm(UUID userId, Instant now) {
		move("Confirm", OrderStatus.PENDING, OrderStatus.CONFIRMED, userId, null, false, now);
	}

	/** {@code CONFIRMED} → {@code PREPARING}; the prepayment guard is the caller's (Order §7.12). */
	public void startPreparing(UUID userId, Instant now) {
		move("StartPreparing", OrderStatus.CONFIRMED, OrderStatus.PREPARING, userId, null, false, now);
	}

	/**
	 * {@code PREPARING} → {@code READY} when the checklist is done, or by a privileged override with a reason (Staff
	 * Ops §16.5); whether the caller may override is checked before.
	 * @throws DomainException {@code CHECKLIST_INCOMPLETE}, {@code ORDER_INVALID_TRANSITION}
	 */
	public void markReady(boolean checklistDone, boolean override, String reason, UUID userId, Instant now) {
		requireStatus("MarkReady", OrderStatus.PREPARING);
		if (!checklistDone && !override) {
			throw new DomainException(OrderErrorCode.CHECKLIST_INCOMPLETE, "Order " + this.id + " checklist not done");
		}
		move("MarkReady", OrderStatus.PREPARING, OrderStatus.READY, userId, reason, override && !checklistDone, now);
	}

	/** {@code READY} → {@code COMPLETED} (PICKUP; {@code DELIVERING} is not used yet). */
	public void complete(UUID userId, Instant now) {
		move("Complete", OrderStatus.READY, OrderStatus.COMPLETED, userId, null, false, now);
	}

	/** A Staff cancel after {@code PREPARING} starts is exceptional (Order §7.6): privileged permission and reason. */
	public boolean staffCancelIsPrivileged() {
		return this.status == OrderStatus.PREPARING || this.status == OrderStatus.READY;
	}

	/**
	 * Staff cancel the whole order (API 04 §3.2, Order §7.6) from {@code PENDING} to {@code READY}. Whether the caller
	 * holds the privileged permission is checked before; releasing the slot and the Payment is the caller's (T5).
	 * @throws DomainException {@code CANCEL_REASON_REQUIRED} without a code, or without a text when privileged;
	 * {@code ORDER_INVALID_TRANSITION} once {@code COMPLETED} or {@code CANCELLED}
	 */
	public void cancelByStaff(String reasonCode, String reasonText, UUID userId, Instant now) {
		if (this.status == OrderStatus.COMPLETED || this.status == OrderStatus.CANCELLED
				|| this.status == OrderStatus.DELIVERING) {
			throw new InvalidTransitionException("Cancel", this.status);
		}
		boolean privileged = staffCancelIsPrivileged();
		if (reasonCode == null || (privileged && reasonText == null)) {
			throw new DomainException(OrderErrorCode.CANCEL_REASON_REQUIRED,
					"Cancel of Order " + this.id + " needs " + ((reasonCode == null) ? "reasonCode" : "reason"));
		}
		OrderStatus from = this.status;
		this.status = OrderStatus.CANCELLED;
		this.cancelledAt = now;
		this.cancelReasonCode = reasonCode;
		this.cancelReasonText = reasonText;
		this.cancelledByActorType = "USER";
		this.cancelledByUserId = userId;
		this.updatedAt = now;
		this.timeline.add(OrderStatusChange.byUser(from, OrderStatus.CANCELLED, "CancelOrder", userId, "STAFF",
				reasonCode, privileged, now));
	}

	/**
	 * The job cancels the whole order when Payment asks (Payment §9.8, Decision BJ1–BJ2): only before preparation
	 * starts ({@code PENDING} / {@code CONFIRMED}); Order decides, so anything later is left as it is. Releasing the
	 * slot and the Payment is the caller's (T5).
	 * @return whether the Order was cancelled
	 */
	public boolean cancelByJob(String reasonCode, Instant now) {
		if (this.status != OrderStatus.PENDING && this.status != OrderStatus.CONFIRMED) {
			return false;
		}
		OrderStatus from = this.status;
		this.status = OrderStatus.CANCELLED;
		this.cancelledAt = now;
		this.cancelReasonCode = reasonCode;
		this.cancelReasonText = null;
		this.cancelledByActorType = "JOB";
		this.cancelledByUserId = null;
		this.updatedAt = now;
		this.timeline.add(OrderStatusChange.byJob(from, OrderStatus.CANCELLED, "CancelOrder", reasonCode, now));
		return true;
	}

	/** The checklist is ticked only while preparing (Staff Ops §16.5). */
	public void requirePreparing(String command) {
		requireStatus(command, OrderStatus.PREPARING);
	}

	private void requireStatus(String command, OrderStatus expected) {
		if (this.status != expected) {
			throw new InvalidTransitionException(command, this.status);
		}
	}

	private void move(String command, OrderStatus from, OrderStatus to, UUID userId, String reason, boolean privileged,
			Instant now) {
		requireStatus(command, from);
		this.status = to;
		this.updatedAt = now;
		this.timeline.add(OrderStatusChange.byUser(from, to, command, userId, "STAFF", reason, privileged, now));
	}

	@Override
	public UUID getId() {
		return this.id;
	}

	public String getOrderType() {
		return this.orderType;
	}

	public String getSource() {
		return this.source;
	}

	public String getFulfillmentType() {
		return this.fulfillmentType;
	}

	public String getFulfillmentTiming() {
		return this.fulfillmentTiming;
	}

	/** The slot claim of Create Order, given back on cancellation (T5). */
	public UUID getCapacityClaimId() {
		return this.capacityClaimId;
	}

	public String getCustomerNote() {
		return this.customerNote;
	}

	public long getGrossProductSubtotal() {
		return this.grossProductSubtotal;
	}

	public long getProductDiscountTotal() {
		return this.productDiscountTotal;
	}

	public long getOrderDiscountTotal() {
		return this.orderDiscountTotal;
	}

	public long getDeliveryFee() {
		return this.deliveryFee;
	}

	public long getDeliveryDiscountTotal() {
		return this.deliveryDiscountTotal;
	}

	/** The sum of the items' quantities (API 04 §2). */
	public int getItemCount() {
		return this.items.stream().mapToInt(OrderItem::getQuantity).sum();
	}

	@Override
	public boolean isNew() {
		return this.isNew;
	}

	@PostPersist
	@PostLoad
	void markNotNew() {
		this.isNew = false;
	}

	public String getOrderCode() {
		return this.orderCode;
	}

	public UUID getCustomerId() {
		return this.customerId;
	}

	public UUID getBranchId() {
		return this.branchId;
	}

	public OrderStatus getStatus() {
		return this.status;
	}

	public LocalDate getRequestedDate() {
		return this.requestedDate;
	}

	public LocalTime getSlotStart() {
		return this.slotStart;
	}

	public LocalTime getSlotEnd() {
		return this.slotEnd;
	}

	public Instant getRequestedStartAt() {
		return this.requestedStartAt;
	}

	public String getRecipientName() {
		return this.recipientName;
	}

	public String getRecipientPhone() {
		return this.recipientPhone;
	}

	public long getGrandTotal() {
		return this.grandTotal;
	}

	public Instant getSelfCancelDeadline() {
		return this.selfCancelDeadline;
	}

	public Instant getPlacedAt() {
		return this.placedAt;
	}

	public long getVersion() {
		return this.version;
	}

	public List<OrderItem> getItems() {
		return List.copyOf(this.items);
	}

	public List<OrderStatusChange> getTimeline() {
		return List.copyOf(this.timeline);
	}

}
