package vn.hayi.shop.order.web.backoffice;

import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;

import vn.hayi.shop.order.application.BranchOrderQueries;
import vn.hayi.shop.order.application.CustomerOrderQueries;
import vn.hayi.shop.payment.api.OrderPayments.PaymentState;
import vn.hayi.shop.platform.web.spec.backoffice.model.BranchOrderDetailBranchDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.BranchOrderDetailDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.BranchOrderDiscountDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.BranchOrderDetailFulfillmentDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.BranchOrderDetailRecipientDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ChecklistProgressDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderBoardItemDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderBoardPaymentDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderLineDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderLineOptionDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderPaymentDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderStatusDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderTimelineEntryDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderTotalsDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PreparationLineDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PreparationQueueItemDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PreparationUnitDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.SettlementStatusDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.StaffOrderActionDto;
import vn.hayi.shop.shared.contact.PhoneMask;

/**
 * The Backoffice contract's Order shapes (API 04 §1, §3.1). The phone is masked on the Board, and in the detail
 * unless the caller holds {@code CUSTOMER_PII_VIEW} (API README §10).
 */
final class BackofficeOrderDtos {

	private BackofficeOrderDtos() {
	}

	static OrderBoardItemDto toDto(BranchOrderQueries.BoardItem item) {
		BranchOrderQueries.BoardPayment payment = item.payment();
		return new OrderBoardItemDto(item.orderId(), item.orderCode(), OrderStatusDto.fromValue(item.status()),
				item.requestedDate(), time(item.slotStart()), time(item.slotEnd()), Math.toIntExact(item.minutesToSlot()),
				item.late(), item.itemCount(), item.grandTotal(), item.recipientName(),
				PhoneMask.mask(item.recipientPhone()),
				new OrderBoardPaymentDto(OrderBoardPaymentDto.MethodEnum.fromValue(payment.method()),
						SettlementStatusDto.fromValue(payment.settlementStatus()), payment.workflowState(),
						payment.eligibleForConfirmation(), payment.ineligibleReasons()),
				new ChecklistProgressDto(item.checklistDone(), item.checklistTotal()), actions(item.allowedActions()));
	}

	static BranchOrderDetailDto toDto(CustomerOrderQueries.Detail order, boolean fullPhone) {
		CustomerOrderQueries.Totals totals = order.totals();
		PaymentState payment = order.payment();
		return new BranchOrderDetailDto(order.orderId(), order.orderCode(),
				BranchOrderDetailDto.OrderTypeEnum.fromValue(order.orderType()),
				BranchOrderDetailDto.SourceEnum.fromValue(order.source()),
				new BranchOrderDetailBranchDto(order.branch().branchId(), order.branch().name(),
						order.branch().timezone()),
				OrderStatusDto.fromValue(order.status()),
				new BranchOrderDetailFulfillmentDto(BranchOrderDetailFulfillmentDto.TypeEnum.fromValue(order.fulfillmentType()),
						BranchOrderDetailFulfillmentDto.TimingEnum.fromValue(order.fulfillmentTiming()),
						order.requestedDate(), time(order.slotStart()), time(order.slotEnd())),
				new BranchOrderDetailRecipientDto(order.recipientName(),
						fullPhone ? PhoneMask.national(order.recipientPhone()) : PhoneMask.mask(order.recipientPhone())),
				order.customerNote(), order.items().stream().map(BackofficeOrderDtos::toDto).toList(),
				order.discounts()
					.stream()
					.map(one -> new BranchOrderDiscountDto(one.promotionName(),
							BranchOrderDiscountDto.ScopeEnum.fromValue(one.scope()), one.amount()))
					.toList(),
				new OrderTotalsDto(totals.grossProductSubtotal(), totals.productDiscountTotal(),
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
				null, actions(order.allowedActions()),
				(order.selfCancelDeadline() != null) ? order.selfCancelDeadline().atOffset(ZoneOffset.UTC) : null,
				order.version());
	}

	/** The Barista Screen item (API 04 §3.4): no price, payment or PII by construction (Staff Ops §16.4). */
	static PreparationQueueItemDto toDto(BranchOrderQueries.QueueItem item) {
		return new PreparationQueueItemDto(item.orderId(), item.orderCode(), OrderStatusDto.fromValue(item.status()),
				time(item.slotStart()), Math.toIntExact(item.minutesToSlot()), item.late(),
				item.lines()
					.stream()
					.map(line -> new PreparationLineDto(line.orderItemId(), line.productName(), line.variantName(),
							line.options(), line.note(), line.quantity(), null,
							line.units()
								.stream()
								.map(unit -> new PreparationUnitDto(unit.unitIndex(),
										PreparationUnitDto.StatusEnum.fromValue(unit.status())))
								.toList()))
					.toList());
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

	private static List<StaffOrderActionDto> actions(List<String> actions) {
		return actions.stream().map(StaffOrderActionDto::fromValue).toList();
	}

	private static String time(LocalTime time) {
		return (time != null) ? time.toString() : null;
	}

}
