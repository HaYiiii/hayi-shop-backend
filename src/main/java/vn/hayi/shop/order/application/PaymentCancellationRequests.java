package vn.hayi.shop.order.application;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import vn.hayi.shop.platform.outbox.OutboxHandler;
import vn.hayi.shop.platform.outbox.OutboxMessage;

/**
 * Order's answer to Payment's {@code PaymentCancellationRequested} (Payment §9.8, Decision BJ2): Order decides and
 * cancels as {@code JOB} through {@link CancelOrderService#cancelByJob}. A refusal is final and logged, not retried;
 * a second delivery finds the Order cancelled and does nothing.
 */
@Component
class PaymentCancellationRequests implements OutboxHandler {

	static final String CANCELLATION_REQUESTED = "PaymentCancellationRequested";

	/** The job behind the request, as the audit names it. */
	static final String JOB = "payment-review-auto-cancel";

	private static final Logger LOG = LoggerFactory.getLogger(PaymentCancellationRequests.class);

	private final CancelOrderService cancels;

	private final JsonMapper mapper;

	PaymentCancellationRequests(CancelOrderService cancels, JsonMapper mapper) {
		this.cancels = cancels;
		this.mapper = mapper;
	}

	@Override
	public String name() {
		return "order.PaymentCancellationRequests";
	}

	@Override
	public boolean handles(String eventType) {
		return CANCELLATION_REQUESTED.equals(eventType);
	}

	@Override
	public void handle(OutboxMessage message) {
		JsonNode payload = this.mapper.readTree(message.payload());
		UUID orderId = UUID.fromString(payload.path("orderId").asString());
		UUID branchId = UUID.fromString(payload.path("branchId").asString());
		String reasonCode = payload.path("reasonCode").asString();
		CancelOrderService.JobCancel outcome = this.cancels.cancelByJob(orderId, branchId, reasonCode, JOB);
		if (outcome == CancelOrderService.JobCancel.CANCELLED) {
			LOG.info("Order {} cancelled: {} ({})", orderId, reasonCode, message.eventId());
		}
		else if (outcome != CancelOrderService.JobCancel.ALREADY_CANCELLED) {
			LOG.warn("Order {} not cancelled on {} ({}): {}", orderId, CANCELLATION_REQUESTED, message.eventId(),
					outcome);
		}
	}

}
