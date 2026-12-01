package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * The Customer's order history and order detail (BE #124, API 04 §1–§2, Order §7.5–§7.6, API README §3.2, §5, §8),
 * over the fixture of {@link CustomerOrderTestSupport}.
 */
class CustomerOrderHistoryTest extends CustomerOrderTestSupport {

	@Test
	void theDetailShowsTheOrderWithItsPaymentTimelineAndCancelAction() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 2);

		MockHttpServletResponse detail = detail(this.customer, orderId);

		assertThat(detail.getStatus()).as(detail.getContentAsString()).isEqualTo(200);
		String body = detail.getContentAsString();
		Map<String, Object> order = row("SELECT order_code, version FROM ord_order WHERE id = UUID_TO_BIN(?)", orderId);
		assertThat(detail.getHeader("ETag")).isEqualTo("\"v" + order.get("version") + "\"");
		assertThat(JsonPath.<Integer>read(body, "$.version")).isEqualTo(((Number) order.get("version")).intValue());
		assertThat(JsonPath.<String>read(body, "$.orderCode")).isEqualTo(order.get("order_code"));
		assertThat(JsonPath.<String>read(body, "$.orderType")).isEqualTo("INDIVIDUAL");
		assertThat(JsonPath.<String>read(body, "$.source")).isEqualTo("CUSTOMER_WEB");
		assertThat(JsonPath.<String>read(body, "$.status")).isEqualTo("PENDING");
		assertThat(JsonPath.<String>read(body, "$.branch.branchId")).isEqualTo(this.branch.toString());
		assertThat(JsonPath.<String>read(body, "$.branch.name")).isEqualTo("HaYi test");
		assertThat(JsonPath.<String>read(body, "$.branch.timezone")).isEqualTo("Asia/Ho_Chi_Minh");
		assertThat(JsonPath.<Map<String, Object>>read(body, "$.fulfillment")).containsEntry("type", "PICKUP")
			.containsEntry("timing", "SCHEDULED")
			.containsEntry("requestedDate", DAY.toString())
			.containsEntry("slotStart", "09:30")
			.containsEntry("slotEnd", "10:00");
		assertThat(JsonPath.<String>read(body, "$.recipient.name")).isEqualTo("Ngọc Hà");
		assertThat(JsonPath.<String>read(body, "$.recipient.phone")).isEqualTo(this.customer.phone());
		assertThat(JsonPath.<Map<String, Object>>read(body, "$.items[0]")).containsEntry("lineNo", 1)
			.containsEntry("productName", "Matcha Latte")
			.containsEntry("variantName", "L")
			.containsEntry("quantity", 2)
			.containsEntry("unitPrice", 70000)
			.containsEntry("grossLineTotal", 140000)
			.containsEntry("netLineTotal", 140000)
			.containsEntry("participant", null);
		assertThat(JsonPath.<Map<String, Object>>read(body, "$.items[0].options[0]"))
			.containsEntry("optionGroupName", "Sữa")
			.containsEntry("optionItemName", "Sữa yến mạch")
			.containsEntry("extraPrice", 10000);
		assertThat(JsonPath.<List<Object>>read(body, "$.discounts")).isEmpty();
		assertThat(JsonPath.<Integer>read(body, "$.totals.grandTotal")).isEqualTo(140000);
		assertThat(JsonPath.<List<String>>read(body, "$.timeline[*].status")).containsExactly("PENDING");
		assertThat(body).contains("\"pendingRevision\":null", "\"customerNote\":null");
		assertThat(JsonPath.<List<String>>read(body, "$.allowedActions")).as("PENDING may be cancelled (Order §7.6)")
			.containsExactly("CANCEL");
		Instant slotStart = ZonedDateTime.of(DAY, LocalTime.of(9, 30), BranchTime.DEFAULT_ZONE).toInstant();
		assertThat(Instant.parse(JsonPath.read(body, "$.selfCancelDeadline")))
			.isEqualTo(slotStart.minus(60, ChronoUnit.MINUTES));

		Map<String, Object> payment = row("SELECT BIN_TO_UUID(id) AS id, payment_method, settlement_status,"
				+ " workflow_state, payable_amount, paid_amount, refunded_amount FROM pay_payment"
				+ " WHERE order_id = UUID_TO_BIN(?)", orderId);
		assertThat(JsonPath.<Map<String, Object>>read(body, "$.payment")).as("composed from the Payment (Order §7.5)")
			.containsEntry("paymentId", payment.get("id"))
			.containsEntry("method", "PAY_AT_STORE")
			.containsEntry("settlementStatus", "UNPAID")
			.containsEntry("workflowState", payment.get("workflow_state"))
			.containsEntry("payableAmount", 140000)
			.containsEntry("paidAmount", 0)
			.containsEntry("refundedAmount", 0)
			.containsEntry("outstandingAmount", 140000);
		assertThat(payment).containsEntry("payment_method", "PAY_AT_STORE")
			.containsEntry("settlement_status", "UNPAID")
			.containsEntry("payable_amount", 140000L);
	}

	@Test
	void anotherCustomersOrderOrAnUnknownOneIsNotFound() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		Customer other = signIn("Minh");

		assertProblem(detail(other, orderId), 404, "ORDER_NOT_FOUND");
		assertProblem(detail(this.customer, UUID.randomUUID().toString()), 404, "ORDER_NOT_FOUND");
		assertThat(JsonPath.<List<Object>>read(history(other, "").getContentAsString(), "$.items"))
			.as("not in the other Customer's history either")
			.isEmpty();
	}

	@Test
	void allowedActionsFollowTheSelfCancelRule() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);

		setState(orderId, "CONFIRMED", Instant.now().plus(1, ChronoUnit.HOURS));
		assertThat(allowedActions(orderId)).as("CONFIRMED before the cutoff").containsExactly("CANCEL");
		setState(orderId, "CONFIRMED", null);
		assertThat(allowedActions(orderId)).as("CONFIRMED, no cutoff").containsExactly("CANCEL");
		setState(orderId, "CONFIRMED", Instant.now().minus(1, ChronoUnit.MINUTES));
		assertThat(allowedActions(orderId)).as("CONFIRMED after the cutoff").isEmpty();
		setState(orderId, "PREPARING", null);
		assertThat(allowedActions(orderId)).as("PREPARING").isEmpty();
	}

	@Test
	void theHistoryIsNewestFirstAndPagesWithTheCursor() throws Exception {
		List<String> placed = new ArrayList<>();
		for (int i = 1; i <= 3; i++) {
			placed.add(placeOrder(this.customer, this.branch, i));
		}
		Customer other = signIn("Minh");
		placeOrder(other, this.branch, 1);

		MockHttpServletResponse first = history(this.customer, "?limit=2");

		assertThat(first.getStatus()).as(first.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<List<String>>read(first.getContentAsString(), "$.items[*].orderId"))
			.containsExactly(placed.get(2), placed.get(1));
		assertThat(JsonPath.<Integer>read(first.getContentAsString(), "$.page.limit")).isEqualTo(2);
		Map<String, Object> newest = JsonPath.read(first.getContentAsString(), "$.items[0]");
		assertThat(newest).containsEntry("branchName", "HaYi test")
			.containsEntry("status", "PENDING")
			.containsEntry("requestedDate", DAY.toString())
			.containsEntry("slotStart", "09:30")
			.containsEntry("grandTotal", 210000)
			.containsEntry("itemCount", 3)
			.containsEntry("paymentSettlementStatus", "UNPAID");
		String cursor = JsonPath.read(first.getContentAsString(), "$.page.nextCursor");
		assertThat(cursor).isNotBlank();

		MockHttpServletResponse second = history(this.customer, "?limit=2&cursor=" + cursor);

		assertThat(JsonPath.<List<String>>read(second.getContentAsString(), "$.items[*].orderId"))
			.containsExactly(placed.get(0));
		assertThat(second.getContentAsString()).contains("\"nextCursor\":null");
	}

	@Test
	void theHistoryFiltersByStatusAndBranch() throws Exception {
		UUID otherBranch = branchWithPickup(null);
		String here = placeOrder(this.customer, this.branch, 1);
		String there = placeOrder(this.customer, otherBranch, 1);
		setState(there, "CONFIRMED", null);

		assertThat(orderIds(history(this.customer, "?branchId=" + otherBranch))).containsExactly(there);
		assertThat(orderIds(history(this.customer, "?status=PENDING"))).containsExactly(here);
		assertThat(orderIds(history(this.customer, "?status=PENDING,CONFIRMED"))).containsExactly(there, here);
		assertThat(orderIds(history(this.customer, "?status=CONFIRMED&branchId=" + this.branch))).isEmpty();
	}

	@Test
	void aCursorNotGivenOutOrALimitOutOfRangeIsRefused() throws Exception {
		assertProblem(history(this.customer, "?cursor=not-a-cursor"), 400, "VALIDATION_FAILED");
		assertProblem(history(this.customer, "?limit=51"), 400, "VALIDATION_FAILED");
		assertProblem(history(this.customer, "?limit=0"), 400, "VALIDATION_FAILED");
	}

	// --- helpers --------------------------------------------------------------------------------------------------

	private MockHttpServletResponse detail(Customer customer, String orderId) throws Exception {
		return perform(customer, get("/api/customer/v1/orders/" + orderId));
	}

	private MockHttpServletResponse history(Customer customer, String query) throws Exception {
		return perform(customer, get("/api/customer/v1/orders" + query));
	}

	private static List<String> orderIds(MockHttpServletResponse response) throws Exception {
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
		return JsonPath.read(response.getContentAsString(), "$.items[*].orderId");
	}

	private List<String> allowedActions(String orderId) throws Exception {
		MockHttpServletResponse detail = detail(this.customer, orderId);
		assertThat(detail.getStatus()).as(detail.getContentAsString()).isEqualTo(200);
		return JsonPath.read(detail.getContentAsString(), "$.allowedActions");
	}

	/** Confirming and preparing come in later slices (S6); the state is set directly. */
	private void setState(String orderId, String status, Instant selfCancelDeadline) {
		this.jdbc.sql("UPDATE ord_order SET status = ?, self_cancel_deadline = ? WHERE id = UUID_TO_BIN(?)")
			.params(status, selfCancelDeadline, orderId)
			.update();
	}

}
