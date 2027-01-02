package vn.hayi.shop.promotion.api;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * What the Promotion usage log shows of each Order (API 11 §1.2). Declared here and implemented by the Order module,
 * so Promotion never depends on Order.
 */
public interface PromotionOrderLabels {

	/** @param recipientPhone in full: the caller masks it */
	record OrderLabel(String orderCode, String recipientName, String recipientPhone) {
	}

	/** One entry per Order found; unknown ids are left out. */
	Map<UUID, OrderLabel> labels(Collection<UUID> orderIds);

}
