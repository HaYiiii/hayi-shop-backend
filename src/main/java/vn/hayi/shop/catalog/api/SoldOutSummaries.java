package vn.hayi.shop.catalog.api;

import java.util.Set;
import java.util.UUID;

/**
 * What is stopped at a Branch now, for the sold-out digest (Notification §14.10, Decision BQ4): Catalog stays the
 * source of sold-out and reopen truth, Notification only counts and compares. The same rule as the Sold-out workspace
 * (API 08 §3, BE #216).
 */
public interface SoldOutSummaries {

	/**
	 * One key per Product, size or option item that is itself {@code SOLD_OUT} or {@code PAUSED} at the Branch:
	 * {@code PRODUCT:<id>}, {@code VARIANT:<id>} or {@code OPTION_ITEM:<id>}. Products that sizes or options leave
	 * unsellable are not counted again.
	 */
	Set<String> stoppedTargets(UUID branchId);

}
