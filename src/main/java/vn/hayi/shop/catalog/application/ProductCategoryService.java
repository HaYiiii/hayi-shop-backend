package vn.hayi.shop.catalog.application;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import vn.hayi.shop.catalog.api.ProductCategories;
import vn.hayi.shop.platform.persistence.UuidBinary;

/** {@link ProductCategories}, in one query. */
@Service
class ProductCategoryService implements ProductCategories {

	private final JdbcClient jdbc;

	ProductCategoryService(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	public Map<UUID, Set<UUID>> categoriesOf(Collection<UUID> productIds) {
		Map<UUID, Set<UUID>> categories = new HashMap<>();
		if (productIds.isEmpty()) {
			return categories;
		}
		List<byte[]> ids = productIds.stream().distinct().map(UuidBinary::toBytes).toList();
		this.jdbc.sql("""
				SELECT p.id, p.primary_category_id, c.parent_id
				FROM cat_product p LEFT JOIN cat_category c ON c.id = p.primary_category_id
				WHERE p.id IN (:ids)""")
			.param("ids", ids)
			.query((rs, n) -> {
				Set<UUID> of = new LinkedHashSet<>();
				byte[] primary = rs.getBytes("primary_category_id");
				byte[] parent = rs.getBytes("parent_id");
				if (primary != null) {
					of.add(UuidBinary.fromBytes(primary));
				}
				if (parent != null) {
					of.add(UuidBinary.fromBytes(parent));
				}
				return Map.entry(UuidBinary.fromBytes(rs.getBytes("id")), Set.copyOf(of));
			})
			.list()
			.forEach(entry -> categories.put(entry.getKey(), entry.getValue()));
		return categories;
	}

}
