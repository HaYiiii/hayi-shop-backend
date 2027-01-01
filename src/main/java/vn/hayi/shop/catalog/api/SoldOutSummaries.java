package vn.hayi.shop.catalog.api;

import java.util.Set;
import java.util.UUID;

/**
 * What is stopped at a Branch now, for the sold-out digest (Notification §14.10, Decisions BQ4, BQ5): Catalog stays
 * the source of sold-out and reopen truth, Notification only counts and compares. Keys are {@code PRODUCT:<id>},
 * {@code VARIANT:<id>} or {@code OPTION_ITEM:<id>}.
 */
public interface SoldOutSummaries {

	/**
	 * One key per Product, size or option item on the Branch's menu that is itself {@code SOLD_OUT} or {@code PAUSED}
	 * (the Sold-out workspace rule, API 08 §3). Products that sizes or options leave unsellable are not counted again;
	 * an item taken off the menu is not counted (BQ5).
	 */
	Set<String> stoppedTargets(UUID branchId);

	/**
	 * The keys of every item still on the Branch's menu, stopped or not (BQ5): a Product listed here (not
	 * {@code NOT_AVAILABLE}) and {@code ACTIVE}; a size of such a Product, {@code ACTIVE} and not turned off here; an
	 * option item and its group {@code ACTIVE}, not turned off here. A stopped item of the previous digest that is on
	 * the menu and no longer stopped has reopened; one that left the menu has not.
	 */
	Set<String> onMenuTargets(UUID branchId);

}
