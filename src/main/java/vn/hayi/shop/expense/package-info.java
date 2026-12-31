/**
 * Expense bounded context: what the shop paid (Sổ chi, Expense §16B, Decision BO). Other modules may only use the
 * {@code api} package. Layout: api / web / application / domain / infrastructure (SOURCE-STRUCTURE.md §2.2).
 */
@ApplicationModule(displayName = "Expense")
package vn.hayi.shop.expense;

import org.springframework.modulith.ApplicationModule;
