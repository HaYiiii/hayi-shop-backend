package vn.hayi.shop.platform.security;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The permission a Backoffice endpoint needs (API 01-security §7, Decision M1), checked after authentication and
 * before the handler runs, so a refused request has no effect. The {@link PermissionEvaluator} decides, in this order:
 * <ol>
 * <li>the caller holds the permission in no scope → {@code 403 PERMISSION_DENIED};</li>
 * <li>a {@code {branchId}} path variable outside the caller's scope, or malformed → {@code 403 BRANCH_SCOPE_DENIED}
 * (API README §3.1);</li>
 * <li>the caller lacks the permission at that Branch → {@code 403 PERMISSION_DENIED}.</li>
 * </ol>
 * Without {@code {branchId}} (a cross-Branch view) holding the permission somewhere is enough; the handler then
 * intersects its data with the caller's Branches. Several permissions must <em>all</em> be held, each checked in that
 * order (e.g. creating a Product sets prices: {@code CATALOG_MANAGE} and {@code CATALOG_PRICE_MANAGE}, Decision Z4).
 * Step-up ({@link RequiresStepUp}) is checked last.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface RequiresPermission {

	Permission[] value();

	/**
	 * {@code true}: holding <em>one</em> of {@link #value} is enough here, and the handler checks the one its request
	 * needs (e.g. an upload's purpose, API 06 §1.1, BE #186). A refusal names the first permission.
	 */
	boolean anyOf() default false;

	/**
	 * {@code true}: only a STORE role's grant counts; a Branch role holding the permission is refused with
	 * {@code 403 PERMISSION_DENIED} (Decision BP2).
	 */
	boolean storeWide() default false;

}
