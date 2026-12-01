package vn.hayi.shop.order.web.customer;

import java.net.URI;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.web.bind.annotation.RestController;

import vn.hayi.shop.cart.api.CheckoutDtos;
import vn.hayi.shop.cart.api.CheckoutPreview;
import vn.hayi.shop.identity.api.CustomerContacts;
import vn.hayi.shop.order.application.CreateOrderService;
import vn.hayi.shop.order.application.PricingAckRequiredException;
import vn.hayi.shop.payment.api.PaymentObligations.PaymentSummary;
import vn.hayi.shop.platform.idempotency.IdempotentCommands;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.web.InvalidFieldsException;
import vn.hayi.shop.platform.web.spec.customer.api.OrdersApi;
import vn.hayi.shop.platform.web.spec.customer.model.CreateOrderRequestDto;
import vn.hayi.shop.platform.web.spec.customer.model.CreateOrderRequestFulfillmentDto;
import vn.hayi.shop.platform.web.spec.customer.model.OrderPaymentSummaryDto;
import vn.hayi.shop.platform.web.spec.customer.model.OrderPlacedDto;

/**
 * Create Order for the signed-in Customer (API 03 §3). Whose Cart and Order it is comes from the session alone (API 03
 * §4); {@code Idempotency-Key} is required (API README §7).
 */
@RestController
class CustomerOrderController implements OrdersApi {

	static final String ORDERS = "/api/customer/v1/orders/";

	private final CreateOrderService orders;

	private final CustomerContacts contacts;

	private final IdempotentCommands idempotent;

	CustomerOrderController(CreateOrderService orders, CustomerContacts contacts, IdempotentCommands idempotent) {
		this.orders = orders;
		this.contacts = contacts;
		this.idempotent = idempotent;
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
				request, note, body.getAcknowledgedFingerprint());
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

	private static OrderPlacedDto toDto(CreateOrderService.Placed placed) {
		PaymentSummary payment = placed.payment();
		return new OrderPlacedDto(placed.orderId(), placed.orderCode(),
				OrderPlacedDto.StatusEnum.fromValue(placed.status()), placed.grandTotal(),
				new OrderPaymentSummaryDto(payment.paymentId(),
						OrderPaymentSummaryDto.MethodEnum.fromValue(payment.method()),
						OrderPaymentSummaryDto.SettlementStatusEnum.fromValue(payment.settlementStatus()),
						payment.requiredPrepaymentAmount(),
						(payment.paymentDueAt() != null) ? payment.paymentDueAt().atOffset(ZoneOffset.UTC) : null,
						// PAY_AT_STORE has nothing to do before the pickup (Decision BA5).
						null));
	}

}
