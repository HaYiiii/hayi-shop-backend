package vn.hayi.shop.order.web.customer;

import java.net.URI;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.web.bind.annotation.RestController;

import vn.hayi.shop.cart.api.CheckoutPreview;
import vn.hayi.shop.identity.api.CustomerContacts;
import vn.hayi.shop.order.application.CancelOrderService;
import vn.hayi.shop.order.application.CreateOrderService;
import vn.hayi.shop.order.application.CustomerOrderQueries;
import vn.hayi.shop.order.application.PricingAckRequiredException;
import vn.hayi.shop.payment.api.OrderPayments.PaymentState;
import vn.hayi.shop.payment.api.PaymentObligations.PaymentSummary;
import vn.hayi.shop.platform.idempotency.IdempotentCommands;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.web.InvalidFieldsException;
import vn.hayi.shop.platform.web.VersionTags;
import vn.hayi.shop.platform.web.spec.customer.api.OrdersApi;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;
import vn.hayi.shop.platform.web.spec.customer.model.CancelOrderRequestDto;
import vn.hayi.shop.platform.web.spec.customer.model.CheckoutTotalsDto;
import vn.hayi.shop.platform.web.spec.customer.model.CreateOrderRequestDto;
import vn.hayi.shop.platform.web.spec.customer.model.CreateOrderRequestFulfillmentDto;
import vn.hayi.shop.platform.web.spec.customer.model.OrderBranchDto;
import vn.hayi.shop.platform.web.spec.customer.model.OrderDetailDto;
import vn.hayi.shop.platform.web.spec.customer.model.OrderDiscountDto;
import vn.hayi.shop.platform.web.spec.customer.model.OrderFulfillmentDto;
import vn.hayi.shop.platform.web.spec.customer.model.OrderLineDto;
import vn.hayi.shop.platform.web.spec.customer.model.OrderLineOptionDto;
import vn.hayi.shop.platform.web.spec.customer.model.OrderPaymentDto;
import vn.hayi.shop.platform.web.spec.customer.model.OrderPaymentSummaryDto;
import vn.hayi.shop.platform.web.spec.customer.model.OrderPlacedDto;
import vn.hayi.shop.platform.web.spec.customer.model.OrderRecipientDto;
import vn.hayi.shop.platform.web.spec.customer.model.OrderStatusDto;
import vn.hayi.shop.platform.web.spec.customer.model.OrderSummaryDto;
import vn.hayi.shop.platform.web.spec.customer.model.OrderSummaryPageDto;
import vn.hayi.shop.platform.web.spec.customer.model.OrderSummaryPagePageDto;
import vn.hayi.shop.platform.web.spec.customer.model.OrderTimelineEntryDto;
import vn.hayi.shop.platform.web.spec.customer.model.SettlementStatusDto;

/**
 * Create Order, order history and order detail for the signed-in Customer (API 03 §3, API 04 §1–§2). Whose Cart and
 * Orders they are comes from the session alone (API 03 §4, API README §3.2); {@code Idempotency-Key} is required on
 * create (API README §7).
 */
@RestController
class CustomerOrderController implements OrdersApi {

	static final String ORDERS = "/api/customer/v1/orders/";

	private final CreateOrderService orders;

	private final CustomerContacts contacts;

	private final IdempotentCommands idempotent;

	private final CustomerOrderQueries queries;

	private final CancelOrderService cancellations;

	CustomerOrderController(CreateOrderService orders, CustomerContacts contacts, IdempotentCommands idempotent,
			CustomerOrderQueries queries, CancelOrderService cancellations) {
		this.orders = orders;
		this.contacts = contacts;
		this.idempotent = idempotent;
		this.queries = queries;
		this.cancellations = cancellations;
	}

	@Override
	public ResponseEntity<OrderPlacedDto> createOrder(CreateOrderRequestDto body, String xCsrfToken,
			String idempotencyKey) {
		CreateOrderRequestFulfillmentDto fulfillment = body.getFulfillment();
		if (fulfillment.getTiming() != CreateOrderRequestFulfillmentDto.TimingEnum.SCHEDULED) {
			// S5 offers SCHEDULED PICKUP only (Decision AZ1, BA5); the preview reports ASAP as an issue.
			throw new InvalidFieldsException(
					List.of(new InvalidFieldsException.Violation("fulfillment.timing", "NOT_SUPPORTED")));
		}
		CheckoutPreview.Request request = CheckoutDtos.request(true, fulfillment.getRequestedDate(),
				fulfillment.getSlotStart(), body.getRecipient(), body.getCouponCode(),
				(body.getPaymentMethod() != null) ? body.getPaymentMethod().getValue() : null, this.contacts);
		String note = (body.getCustomerNote() != null && !body.getCustomerNote().isBlank())
				? body.getCustomerNote().strip() : null;
		CreateOrderService.Command command = new CreateOrderService.Command(body.getBranchId(), body.getCartVersion(),
				request, note, body.getAcknowledgedFingerprint(), body.getExpectedGrandTotal());
		UUID userId = AuthenticatedSession.require().userId();
		try {
			// Cart writes need READ_COMMITTED; the command joins the idempotency transaction, so it is set here.
			return this.idempotent.required("ORDER_CREATE", idempotencyKey, body, OrderPlacedDto.class,
					Isolation.READ_COMMITTED, () -> {
						CreateOrderService.Placed placed = this.orders.create(userId, command);
						return ResponseEntity.created(URI.create(ORDERS + placed.orderId())).body(toDto(placed));
					});
		}
		catch (PricingAckRequiredException ex) {
			throw ex.renderedAs(CheckoutDtos.toDto(ex.pricing()));
		}
	}

	@Override
	public ResponseEntity<OrderSummaryPageDto> listMyOrders(List<OrderStatusDto> status, UUID branchId, String cursor,
			Integer limit) {
		Set<String> statuses = new HashSet<>();
		if (status != null) {
			status.forEach(value -> statuses.add(value.getValue()));
		}
		int size = (limit != null) ? limit : 20;
		CustomerOrderQueries.HistoryPage page = this.queries.history(AuthenticatedSession.require().userId(), statuses,
				branchId, OrderCursor.decode(cursor), size);
		return ResponseEntity.ok(new OrderSummaryPageDto(
				page.items().stream().map(CustomerOrderController::toDto).toList(),
				new OrderSummaryPagePageDto(size).nextCursor(OrderCursor.encode(page.next()))));
	}

	@Override
	public ResponseEntity<OrderDetailDto> cancelMyOrder(UUID orderId, CancelOrderRequestDto body, String xCsrfToken,
			String ifMatch, String idempotencyKey) {
		ExpectedVersion expected = VersionTags.optional(ifMatch);
		String reasonText = (body.getReasonText() != null && !body.getReasonText().isBlank())
				? body.getReasonText().strip() : null;
		UUID userId = AuthenticatedSession.require().userId();
		// Slot writes run READ_COMMITTED, as in T1; with a key the command joins the idempotency transaction.
		return this.idempotent.optional("ORDER_CANCEL", idempotencyKey, body, OrderDetailDto.class,
				Isolation.READ_COMMITTED, () -> {
					this.cancellations.cancel(userId, orderId, expected, body.getReasonCode().getValue(), reasonText);
					CustomerOrderQueries.Detail order = this.queries.detail(userId, orderId);
					return ResponseEntity.ok().eTag(VersionTags.of(order.version())).body(toDto(order));
				});
	}

	@Override
	public ResponseEntity<OrderDetailDto> getMyOrder(UUID orderId) {
		CustomerOrderQueries.Detail order = this.queries.detail(AuthenticatedSession.require().userId(), orderId);
		return ResponseEntity.ok().eTag(VersionTags.of(order.version())).body(toDto(order));
	}

	private static OrderSummaryDto toDto(CustomerOrderQueries.Summary order) {
		return new OrderSummaryDto(order.orderId(), order.orderCode(), order.branchName(),
				OrderStatusDto.fromValue(order.status()), order.requestedDate(), time(order.slotStart()),
				order.grandTotal(), order.itemCount(),
				(order.paymentSettlementStatus() != null)
						? SettlementStatusDto.fromValue(order.paymentSettlementStatus()) : null);
	}

	private static OrderDetailDto toDto(CustomerOrderQueries.Detail order) {
		CustomerOrderQueries.Totals totals = order.totals();
		PaymentState payment = order.payment();
		return new OrderDetailDto(order.orderId(), order.orderCode(),
				OrderDetailDto.OrderTypeEnum.fromValue(order.orderType()), order.source(),
				new OrderBranchDto(order.branch().branchId(), order.branch().name(), order.branch().timezone()),
				OrderStatusDto.fromValue(order.status()),
				new OrderFulfillmentDto(OrderFulfillmentDto.TypeEnum.fromValue(order.fulfillmentType()),
						OrderFulfillmentDto.TimingEnum.fromValue(order.fulfillmentTiming()), order.requestedDate(),
						time(order.slotStart()), time(order.slotEnd())),
				new OrderRecipientDto(order.recipientName(), order.recipientPhone()), order.customerNote(),
				order.items().stream().map(CustomerOrderController::toDto).toList(),
				order.discounts()
					.stream()
					.map(one -> new OrderDiscountDto(one.promotionName(), one.scope(), one.amount()))
					.toList(),
				new CheckoutTotalsDto(totals.grossProductSubtotal(), totals.productDiscountTotal(),
						totals.orderDiscountTotal(), totals.deliveryFee(), totals.deliveryDiscountTotal(),
						totals.grandTotal()),
				new OrderPaymentDto(payment.paymentId(), OrderPaymentDto.MethodEnum.fromValue(payment.method()),
						SettlementStatusDto.fromValue(payment.settlementStatus()), payment.workflowState(),
						payment.payableAmount(), payment.paidAmount(), payment.refundedAmount(),
						payment.outstandingAmount()),
				order.timeline()
					.stream()
					.map(step -> new OrderTimelineEntryDto(OrderStatusDto.fromValue(step.status()),
							step.at().atOffset(ZoneOffset.UTC)))
					.toList(),
				null, order.allowedActions().stream().map(OrderDetailDto.AllowedActionsEnum::fromValue).toList(),
				(order.selfCancelDeadline() != null) ? order.selfCancelDeadline().atOffset(ZoneOffset.UTC) : null,
				order.version());
	}

	private static OrderLineDto toDto(CustomerOrderQueries.Line line) {
		return new OrderLineDto(line.orderItemId(), line.lineNo(), line.productName(), line.variantName(),
				line.options()
					.stream()
					.map(option -> new OrderLineOptionDto(option.optionGroupName(), option.optionItemName(),
							option.extraPrice()))
					.toList(),
				line.note(), line.quantity(), line.unitPrice(), line.grossLineTotal(), line.productDiscountAmount(),
				line.orderDiscountAllocated(), line.netLineTotal(), null);
	}

	/** Branch wall-clock time as {@code HH:mm} (API README §4). */
	private static String time(LocalTime time) {
		return (time != null) ? time.toString() : null;
	}

	private static OrderPlacedDto toDto(CreateOrderService.Placed placed) {
		PaymentSummary payment = placed.payment();
		return new OrderPlacedDto(placed.orderId(), placed.orderCode(),
				OrderPlacedDto.StatusEnum.fromValue(placed.status()), placed.grandTotal(),
				new OrderPaymentSummaryDto(payment.paymentId(),
						OrderPaymentSummaryDto.MethodEnum.fromValue(payment.method()),
						OrderPaymentSummaryDto.SettlementStatusEnum.fromValue(payment.settlementStatus()),
						payment.requiredPrepaymentAmount(),
						(payment.paymentDueAt() != null) ? payment.paymentDueAt().atOffset(ZoneOffset.UTC) : null,
						(payment.nextAction() != null)
								? OrderPaymentSummaryDto.NextActionEnum.fromValue(payment.nextAction()) : null));
	}

}
