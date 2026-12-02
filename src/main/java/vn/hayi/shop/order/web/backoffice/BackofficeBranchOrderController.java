package vn.hayi.shop.order.web.backoffice;

import java.net.URI;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.web.bind.annotation.RestController;

import vn.hayi.shop.cart.api.CheckoutPreview;
import vn.hayi.shop.identity.api.CustomerContacts;
import vn.hayi.shop.order.application.CreateOrderService;
import vn.hayi.shop.order.application.PricingAckRequiredException;
import vn.hayi.shop.platform.idempotency.IdempotentCommands;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.security.Permission;
import vn.hayi.shop.platform.security.PermissionEvaluator;
import vn.hayi.shop.platform.security.RequiresPermission;
import vn.hayi.shop.platform.web.spec.backoffice.api.BranchOrdersApi;
import vn.hayi.shop.platform.web.spec.backoffice.model.CheckoutPricingResultDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderOnBehalfPreviewRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderOnBehalfRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderPlacedDto;

/**
 * Orders of one Branch for Staff (API 04 §3). The {@code {branchId}} path variable puts each endpoint in that Branch's
 * scope (Decision M1). Orders on a Customer's behalf (§3.5) share Create Order's T1 ({@link CreateOrderService}).
 */
@RestController
class BackofficeBranchOrderController implements BranchOrdersApi {

	static final String ORDERS = "/api/backoffice/v1/branches/%s/orders/%s";

	private final CreateOrderService orders;

	private final CustomerContacts contacts;

	private final IdempotentCommands idempotent;

	private final PermissionEvaluator permissions;

	BackofficeBranchOrderController(CreateOrderService orders, CustomerContacts contacts,
			IdempotentCommands idempotent, PermissionEvaluator permissions) {
		this.orders = orders;
		this.contacts = contacts;
		this.idempotent = idempotent;
		this.permissions = permissions;
	}

	@Override
	@RequiresPermission(Permission.ORDER_CREATE_ON_BEHALF)
	public ResponseEntity<CheckoutPricingResultDto> previewOrderOnBehalf(UUID branchId,
			OrderOnBehalfPreviewRequestDto body, String xCsrfToken) {
		CheckoutPreview.Request request = BackofficeCheckoutDtos.request(body.getFulfillment(), body.getRecipient(),
				body.getCouponCode(), (body.getPaymentMethod() != null) ? body.getPaymentMethod().getValue() : null,
				this.contacts);
		CheckoutPreview preview = this.orders.previewOnBehalf(body.getCustomerId(), branchId,
				BackofficeCheckoutDtos.lines(body.getLines()), request);
		return ResponseEntity.ok(BackofficeCheckoutDtos.toDto(preview));
	}

	@Override
	@RequiresPermission(Permission.ORDER_CREATE_ON_BEHALF)
	public ResponseEntity<OrderPlacedDto> createOrderOnBehalf(UUID branchId, OrderOnBehalfRequestDto body,
			String xCsrfToken, String idempotencyKey) {
		CheckoutPreview.Request request = BackofficeCheckoutDtos.request(body.getFulfillment(), body.getRecipient(),
				body.getCouponCode(), (body.getPaymentMethod() != null) ? body.getPaymentMethod().getValue() : null,
				this.contacts);
		UUID staffUserId = AuthenticatedSession.require().userId();
		// API 04 §3.5 (a): a store-wide caller places orders as ADMIN, anyone else as STAFF.
		boolean storeWide = this.permissions.scopeOf(staffUserId, Permission.ORDER_CREATE_ON_BEHALF).everyBranch();
		String note = (body.getCustomerNote() != null && !body.getCustomerNote().isBlank())
				? body.getCustomerNote().strip() : null;
		CreateOrderService.OnBehalfCommand command = new CreateOrderService.OnBehalfCommand(body.getCustomerId(),
				branchId, BackofficeCheckoutDtos.lines(body.getLines()), request, note,
				body.getAcknowledgedFingerprint(), storeWide);
		try {
			return this.idempotent.required("ORDER_CREATE_ON_BEHALF", idempotencyKey, body, OrderPlacedDto.class,
					Isolation.READ_COMMITTED, () -> {
						CreateOrderService.Placed placed = this.orders.createOnBehalf(staffUserId, command);
						return ResponseEntity.created(URI.create(ORDERS.formatted(branchId, placed.orderId())))
							.body(BackofficeCheckoutDtos.toDto(placed));
					});
		}
		catch (PricingAckRequiredException ex) {
			throw ex.renderedAs(BackofficeCheckoutDtos.toDto(ex.pricing()));
		}
	}

}
