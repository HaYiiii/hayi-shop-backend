package vn.hayi.shop.catalog.api;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The Categories a Product belongs to, for Promotion targets (Decision BU4): its primary Category and that Category's
 * parent (the tree has at most 2 levels, Catalog §5.3).
 */
public interface ProductCategories {

	/**
	 * @return one entry per known Product: its primary Category and its parent, without {@code null}s; a Product
	 * without a Category maps to an empty set, an unknown one is left out
	 */
	Map<UUID, Set<UUID>> categoriesOf(Collection<UUID> productIds);

}
