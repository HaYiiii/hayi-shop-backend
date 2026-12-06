package vn.hayi.shop.order.web.backoffice;

import java.net.URI;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.web.bind.annotation.RestController;

import vn.hayi.shop.cart.api.CheckoutPreview;
import vn.hayi.shop.identity.api.CustomerContacts;
import vn.hayi.shop.order.application.BranchOrderQueries;
import vn.hayi.shop.order.application.BulkOrderCommandService;
import vn.hayi.shop.order.application.CreateOrderService;
import vn.hayi.shop.order.application.CustomerOrderQueries;
import vn.hayi.shop.order.application.OrderCommandService;
import vn.hayi.shop.order.application.PricingAckRequiredException;
import vn.hayi.shop.platform.idempotency.IdempotentCommands;
import vn.hayi.shop.platform.security.AccessDecision;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.security.Permission;
import vn.hayi.shop.platform.security.PermissionEvaluator;
import vn.hayi.shop.platform.security.RequiresPermission;
import vn.hayi.shop.platform.web.InvalidFieldsException;
import vn.hayi.shop.platform.web.VersionTags;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.platform.web.spec.backoffice.api.BranchOrdersApi;
import vn.hayi.shop.platform.web.spec.backoffice.model.BranchOrderDetailDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.BulkOrderCommandRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.BulkOrderCommandResultDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.BulkOrderCommandResultResultsInnerDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.CheckoutPricingResultDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderBoardPageDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderCommandRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderOnBehalfPreviewRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderOnBehalfRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderPlacedDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderStatusDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PreparationQueueDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ProductPagePageDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.SettlementStatusDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.StaffCancelReasonDto;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;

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

	private final BranchOrderQueries queries;

	private final OrderCommandService commands;

	private final BulkOrderCommandService bulk;

	BackofficeBranchOrderController(CreateOrderService orders, CustomerContacts contacts,
			IdempotentCommands idempotent, PermissionEvaluator permissions, BranchOrderQueries queries,
			OrderCommandService commands, BulkOrderCommandService bulk) {
		this.orders = orders;
		this.contacts = contacts;
		this.idempotent = idempotent;
		this.permissions = permissions;
		this.queries = queries;
		this.commands = commands;
		this.bulk = bulk;
	}

	@Override
	@RequiresPermission(Permission.ORDER_CONFIRM)
	public ResponseEntity<BulkOrderCommandResultDto> bulkConfirmBranchOrders(UUID branchId,
			BulkOrderCommandRequestDto body, String xCsrfToken, String idempotencyKey) {
		return bulk(branchId, OrderCommandService.Command.CONFIRM, body, idempotencyKey);
	}

	@Override
	@RequiresPermission(Permission.ORDER_PREPARE)
	public ResponseEntity<BulkOrderCommandResultDto> bulkStartPreparingBranchOrders(UUID branchId,
			BulkOrderCommandRequestDto body, String xCsrfToken, String idempotencyKey) {
		return bulk(branchId, OrderCommandService.Command.START_PREPARING, body, idempotencyKey);
	}

	@Override
	@RequiresPermission(Permission.ORDER_PREPARE)
	public ResponseEntity<BulkOrderCommandResultDto> bulkMarkBranchOrdersReady(UUID branchId,
			BulkOrderCommandRequestDto body, String xCsrfToken, String idempotencyKey) {
		return bulk(branchId, OrderCommandService.Command.MARK_READY, body, idempotencyKey);
	}

	@Override
	@RequiresPermission(Permission.ORDER_COMPLETE)
	public ResponseEntity<BulkOrderCommandResultDto> bulkCompleteBranchOrders(UUID branchId,
			BulkOrderCommandRequestDto body, String xCsrfToken, String idempotencyKey) {
		return bulk(branchId, OrderCommandService.Command.COMPLETE, body, idempotencyKey);
	}

	@Override
	@RequiresPermission(Permission.ORDER_CANCEL)
	public ResponseEntity<BulkOrderCommandResultDto> bulkCancelBranchOrders(UUID branchId,
			BulkOrderCommandRequestDto body, String xCsrfToken, String idempotencyKey) {
		return bulk(branchId, OrderCommandService.Command.CANCEL, body, idempotencyKey);
	}

	/**
	 * Staff Ops §16.9: the single command on each Order, each on its own; {@code Idempotency-Key} required so a retry
	 * replays the same results (README §7).
	 */
	private ResponseEntity<BulkOrderCommandResultDto> bulk(UUID branchId, OrderCommandService.Command command,
			BulkOrderCommandRequestDto body, String idempotencyKey) {
		OrderCommandService.Input input = new OrderCommandService.Input(reasonCode(body.getReasonCode()),
				text(body.getReason()), Boolean.TRUE.equals(body.getOverride()),
				holds(Permission.ORDER_READY_OVERRIDE, branchId), holds(Permission.ORDER_CANCEL_PRIVILEGED, branchId));
		if (command == OrderCommandService.Command.MARK_READY && input.override()) {
			// The same for every Order: answered once rather than as N identical failures (review of PR #147).
			if (!input.mayOverride()) {
				throw new DomainException(CommonErrorCode.PERMISSION_DENIED,
						"A bulk override needs ORDER_READY_OVERRIDE at " + branchId);
			}
			if (input.reason() == null) {
				throw new InvalidFieldsException(List.of(new InvalidFieldsException.Violation("reason", "REQUIRED")));
			}
		}
		List<UUID> orderIds = List.copyOf(body.getOrderIds());
		UUID userId = AuthenticatedSession.require().userId();
		// No transaction around the loop: each Order commits in its own, one pool connection at a time (PR #147).
		return this.idempotent.requiredOutsideTransaction("ORDER_BULK_" + command.name(), idempotencyKey, body,
				BulkOrderCommandResultDto.class,
				() -> ResponseEntity.ok(new BulkOrderCommandResultDto(this.bulk
					.execute(branchId, orderIds, command, input, userId)
					.stream()
					.map(result -> new BulkOrderCommandResultResultsInnerDto(result.orderId(),
							result.succeeded() ? BulkOrderCommandResultResultsInnerDto.StatusEnum.SUCCEEDED
									: BulkOrderCommandResultResultsInnerDto.StatusEnum.FAILED,
							result.code()))
					.toList())));
	}

	@Override
	@RequiresPermission(Permission.ORDER_VIEW)
	public ResponseEntity<OrderBoardPageDto> listBranchOrders(UUID branchId, String view, List<OrderStatusDto> status,
			LocalDate requestedDate, String slotStart, List<SettlementStatusDto> paymentState, String q, Integer page,
			Integer size) {
		Set<String> statuses = new HashSet<>();
		if (status != null) {
			status.forEach(value -> statuses.add(value.getValue()));
		}
		Set<String> paymentStates = new HashSet<>();
		if (paymentState != null) {
			paymentState.forEach(value -> paymentStates.add(value.getValue()));
		}
		int pageNumber = (page != null) ? page : 0;
		int pageSize = (size != null) ? size : 20;
		BranchOrderQueries.BoardPage board = this.queries.board(branchId,
				new BranchOrderQueries.BoardQuery((view != null) ? view : "SLOT", statuses, requestedDate,
						(slotStart != null) ? LocalTime.parse(slotStart) : null, paymentStates, q, pageNumber,
						pageSize),
				abilities(branchId));
		int totalPages = (int) ((board.totalItems() + pageSize - 1) / pageSize);
		return ResponseEntity.ok(new OrderBoardPageDto(
				board.items().stream().map(BackofficeOrderDtos::toDto).toList(),
				new ProductPagePageDto(pageNumber, pageSize, board.totalItems(), totalPages)));
	}

	@Override
	@RequiresPermission(Permission.ORDER_VIEW)
	public ResponseEntity<BranchOrderDetailDto> getBranchOrder(UUID branchId, UUID orderId) {
		CustomerOrderQueries.Detail order = this.queries.detail(branchId, orderId, abilities(branchId));
		return ResponseEntity.ok()
			.eTag(VersionTags.of(order.version()))
			.body(BackofficeOrderDtos.toDto(order, holds(Permission.CUSTOMER_PII_VIEW, branchId)));
	}

	@Override
	@RequiresPermission(Permission.ORDER_CONFIRM)
	public ResponseEntity<BranchOrderDetailDto> confirmBranchOrder(UUID branchId, UUID orderId, String xCsrfToken,
			String ifMatch, String idempotencyKey, OrderCommandRequestDto body) {
		return command(branchId, orderId, OrderCommandService.Command.CONFIRM, body, ifMatch, idempotencyKey);
	}

	@Override
	@RequiresPermission(Permission.ORDER_PREPARE)
	public ResponseEntity<BranchOrderDetailDto> startPreparingBranchOrder(UUID branchId, UUID orderId,
			String xCsrfToken, String ifMatch, String idempotencyKey, OrderCommandRequestDto body) {
		return command(branchId, orderId, OrderCommandService.Command.START_PREPARING, body, ifMatch, idempotencyKey);
	}

	@Override
	@RequiresPermission(Permission.ORDER_PREPARE)
	public ResponseEntity<BranchOrderDetailDto> markBranchOrderReady(UUID branchId, UUID orderId, String xCsrfToken,
			String ifMatch, String idempotencyKey, OrderCommandRequestDto body) {
		return command(branchId, orderId, OrderCommandService.Command.MARK_READY, body, ifMatch, idempotencyKey);
	}

	@Override
	@RequiresPermission(Permission.ORDER_COMPLETE)
	public ResponseEntity<BranchOrderDetailDto> completeBranchOrder(UUID branchId, UUID orderId, String xCsrfToken,
			String ifMatch, String idempotencyKey, OrderCommandRequestDto body) {
		return command(branchId, orderId, OrderCommandService.Command.COMPLETE, body, ifMatch, idempotencyKey);
	}

	@Override
	@RequiresPermission(Permission.ORDER_CANCEL)
	public ResponseEntity<BranchOrderDetailDto> cancelBranchOrder(UUID branchId, UUID orderId,
			OrderCommandRequestDto body, String xCsrfToken, String ifMatch, String idempotencyKey) {
		return command(branchId, orderId, OrderCommandService.Command.CANCEL, body, ifMatch, idempotencyKey);
	}

	@Override
	@RequiresPermission(Permission.ORDER_PREPARE)
	public ResponseEntity<PreparationQueueDto> getPreparationQueue(UUID branchId, LocalDate requestedDate,
			String slotStart, List<OrderStatusDto> status) {
		Set<String> statuses = new HashSet<>();
		if (status != null) {
			status.forEach(value -> statuses.add(value.getValue()));
		}
		List<BranchOrderQueries.QueueItem> queue = this.queries.preparationQueue(branchId,
				new BranchOrderQueries.QueueQuery(requestedDate, (slotStart != null) ? LocalTime.parse(slotStart) : null,
						statuses));
		return ResponseEntity.ok(new PreparationQueueDto(queue.stream().map(BackofficeOrderDtos::toDto).toList()));
	}

	@Override
	@RequiresPermission(Permission.ORDER_PREPARE)
	public ResponseEntity<Void> markChecklistUnitDone(UUID branchId, UUID orderId, UUID orderItemId,
			Integer unitIndex, String xCsrfToken) {
		this.commands.markUnit(branchId, orderId, orderItemId, unitIndex, true, AuthenticatedSession.require().userId());
		return ResponseEntity.noContent().build();
	}

	@Override
	@RequiresPermission(Permission.ORDER_PREPARE)
	public ResponseEntity<Void> undoChecklistUnit(UUID branchId, UUID orderId, UUID orderItemId, Integer unitIndex,
			String xCsrfToken) {
		this.commands.markUnit(branchId, orderId, orderItemId, unitIndex, false,
				AuthenticatedSession.require().userId());
		return ResponseEntity.noContent().build();
	}

	/**
	 * One semantic command (API 04 §3.2): {@code If-Match} optional (O5), {@code Idempotency-Key} optional (README §7);
	 * answers the Order after the change.
	 */
	private ResponseEntity<BranchOrderDetailDto> command(UUID branchId, UUID orderId,
			OrderCommandService.Command command, OrderCommandRequestDto body, String ifMatch, String idempotencyKey) {
		ExpectedVersion expected = VersionTags.optional(ifMatch);
		OrderCommandRequestDto request = (body != null) ? body : new OrderCommandRequestDto();
		OrderCommandService.Input input = new OrderCommandService.Input(reasonCode(request.getReasonCode()),
				text(request.getReason()), Boolean.TRUE.equals(request.getOverride()),
				holds(Permission.ORDER_READY_OVERRIDE, branchId), holds(Permission.ORDER_CANCEL_PRIVILEGED, branchId));
		UUID userId = AuthenticatedSession.require().userId();
		return this.idempotent.optional("ORDER_" + command.name(), idempotencyKey, request,
				BranchOrderDetailDto.class, Isolation.READ_COMMITTED, () -> {
					this.commands.execute(branchId, orderId, command, input, expected, userId);
					CustomerOrderQueries.Detail order = this.queries.detail(branchId, orderId, abilities(branchId));
					return ResponseEntity.ok()
						.eTag(VersionTags.of(order.version()))
						.body(BackofficeOrderDtos.toDto(order, holds(Permission.CUSTOMER_PII_VIEW, branchId)));
				});
	}

	/** One of the Staff cancel reasons (D3i, 2026-12-06); the enum already refused any other value with 400. */
	private static String reasonCode(StaffCancelReasonDto reason) {
		return (reason != null) ? reason.getValue() : null;
	}

	private static String text(String value) {
		return (value != null && !value.isBlank()) ? value.strip() : null;
	}

	/** The caller's order permissions at this Branch, for {@code allowedActions} (API 04 §3.1). */
	private BranchOrderQueries.StaffAbilities abilities(UUID branchId) {
		return new BranchOrderQueries.StaffAbilities(holds(Permission.ORDER_CONFIRM, branchId),
				holds(Permission.ORDER_PREPARE, branchId), holds(Permission.ORDER_COMPLETE, branchId),
				holds(Permission.ORDER_CANCEL, branchId), holds(Permission.ORDER_CANCEL_PRIVILEGED, branchId));
	}

	private boolean holds(Permission permission, UUID branchId) {
		return this.permissions.evaluate(AuthenticatedSession.require().userId(), permission,
				Optional.of(branchId)) == AccessDecision.GRANTED;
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
