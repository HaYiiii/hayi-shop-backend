package vn.hayi.shop.order.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import vn.hayi.shop.shared.error.DomainException;

/** Order §7.6, Decision BA1–BA2: when the Customer may cancel, and what cancelling records. */
class OrderSelfCancelTest {

	private static final Instant NOW = Instant.parse("2030-01-07T01:00:00Z");

	private static final Instant DEADLINE = Instant.parse("2030-01-07T01:30:00Z");

	@Test
	void aConfirmedOrderMayBeCancelledUntilJustBeforeTheDeadline() {
		Order order = order(DEADLINE);
		confirm(order);

		assertThat(order.selfCancellable(DEADLINE.minusNanos(1))).as("1 ns before").isTrue();
		assertThat(order.selfCancellable(DEADLINE)).as("at the deadline").isFalse();
		assertThat(order.selfCancellable(DEADLINE.plusNanos(1))).isFalse();
	}

	@Test
	void aPendingOrderMayAlwaysBeCancelledAndNoDeadlineMeansNoCutoff() {
		assertThat(order(DEADLINE).selfCancellable(DEADLINE.plusSeconds(3600))).as("PENDING").isTrue();
		Order noCutoff = order(null);
		confirm(noCutoff);
		assertThat(noCutoff.selfCancellable(NOW.plusSeconds(86_400))).isTrue();
	}

	@Test
	void cancellingRecordsTheReasonAndTheStepAndCannotBeRepeated() {
		Order order = order(DEADLINE);
		UUID userId = UUID.randomUUID();

		order.cancelByCustomer("OTHER", "Đổi lịch", userId, NOW);

		assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
		assertThat(order.getTimeline()).extracting(OrderStatusChange::getToStatus)
			.containsExactly(OrderStatus.PENDING, OrderStatus.CANCELLED);
		assertThat(order.selfCancellable(NOW)).isFalse();
		assertThatThrownBy(() -> order.cancelByCustomer("OTHER", null, userId, NOW))
			.isInstanceOfSatisfying(DomainException.class,
					ex -> assertThat(ex.code()).isEqualTo(OrderErrorCode.ORDER_SELF_CANCEL_NOT_ALLOWED));
	}

	private static Order order(Instant selfCancelDeadline) {
		OrderItem item = OrderItem.of(1, UUID.randomUUID(), UUID.randomUUID(), "Matcha Latte", "L", 1, 70000, 10000,
				null, List.of(), NOW);
		return Order.placePickup(new Order.Placement(UUID.randomUUID(), "HY300107ABCDE", UUID.randomUUID(),
				UUID.randomUUID(), LocalDate.of(2030, 1, 7), LocalTime.of(9, 30), LocalTime.of(10, 0),
				Instant.parse("2030-01-07T02:30:00Z"), UUID.randomUUID(), "Ngọc Hà", "+84901234567", null,
				List.of(item), selfCancelDeadline), UUID.randomUUID(), NOW);
	}

	/** Confirming comes in S6; the state is set the way the database would hold it. */
	private static void confirm(Order order) {
		try {
			var status = Order.class.getDeclaredField("status");
			status.setAccessible(true);
			status.set(order, OrderStatus.CONFIRMED);
		}
		catch (ReflectiveOperationException ex) {
			throw new IllegalStateException(ex);
		}
	}

}
