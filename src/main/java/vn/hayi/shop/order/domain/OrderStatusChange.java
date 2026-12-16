package vn.hayi.shop.order.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import vn.hayi.shop.shared.id.UuidV7;

/** One step of the Order timeline (ERD 07 {@code ord_order_status_history}, API 04 §1 {@code timeline}). */
@Entity
@Table(name = "ord_order_status_history")
public class OrderStatusChange {

	@Id
	private UUID id;

	@Enumerated(EnumType.STRING)
	private OrderStatus fromStatus;

	@Enumerated(EnumType.STRING)
	private OrderStatus toStatus;

	private String command;

	private String actorType;

	private UUID actorUserId;

	private String actorPersona;

	private String reason;

	@Column(name = "is_privileged")
	private boolean privileged;

	private Instant occurredAt;

	protected OrderStatusChange() {
	}

	static OrderStatusChange byUser(OrderStatus from, OrderStatus to, String command, UUID userId, String persona,
			String reason, Instant now) {
		return byUser(from, to, command, userId, persona, reason, false, now);
	}

	/** @param privileged an exceptional step: a cancel after {@code PREPARING}, a {@code READY} override (§16.5) */
	static OrderStatusChange byUser(OrderStatus from, OrderStatus to, String command, UUID userId, String persona,
			String reason, boolean privileged, Instant now) {
		OrderStatusChange change = new OrderStatusChange();
		change.id = UuidV7.generate();
		change.fromStatus = from;
		change.toStatus = to;
		change.command = command;
		change.actorType = "USER";
		change.actorUserId = userId;
		change.actorPersona = persona;
		change.reason = reason;
		change.privileged = privileged;
		change.occurredAt = now;
		return change;
	}

	/** A step a job took (ERD 07 {@code actor_type = JOB}): no user, no persona. */
	static OrderStatusChange byJob(OrderStatus from, OrderStatus to, String command, String reason, Instant now) {
		OrderStatusChange change = byUser(from, to, command, null, null, reason, false, now);
		change.actorType = "JOB";
		return change;
	}

	public OrderStatus getToStatus() {
		return this.toStatus;
	}

	public Instant getOccurredAt() {
		return this.occurredAt;
	}

}
