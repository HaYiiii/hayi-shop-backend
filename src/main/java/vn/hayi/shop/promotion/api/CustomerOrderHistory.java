package vn.hayi.shop.promotion.api;

import java.util.UUID;

/**
 * What Promotion needs to know about a Customer's Orders for {@code firstOrderOnly} (Decision BU7). Declared here and
 * implemented by the Order module, so neither Cart nor Promotion depends on Order.
 */
public interface CustomerOrderHistory {

	/** Whether the Customer has an Order other than a {@code CANCELLED} one: then no order of theirs is a first. */
	boolean hasOrdered(UUID customerId);

}
