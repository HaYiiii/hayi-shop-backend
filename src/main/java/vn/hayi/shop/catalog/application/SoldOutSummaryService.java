package vn.hayi.shop.catalog.application;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import vn.hayi.shop.catalog.api.SoldOutSummaries;
import vn.hayi.shop.platform.persistence.UuidBinary;

/**
 * {@link SoldOutSummaries}: the stops come from the Sold-out workspace, so both follow one rule, kept to what is still
 * on the menu (Decision BQ5); the menu is read with one query per level.
 */
@Service
class SoldOutSummaryService implements SoldOutSummaries {

	private final SoldOutWorkspaceService workspaces;

	private final JdbcClient jdbc;

	SoldOutSummaryService(SoldOutWorkspaceService workspaces, JdbcClient jdbc) {
		this.workspaces = workspaces;
		this.jdbc = jdbc;
	}

	@Override
	public Set<String> stoppedTargets(UUID branchId) {
		SoldOutWorkspaceService.Workspace workspace = this.workspaces.read(branchId);
		Set<String> keys = new HashSet<>();
		workspace.products().forEach(product -> keys.add("PRODUCT:" + product.productId()));
		workspace.variants().forEach(variant -> keys.add("VARIANT:" + variant.variantId()));
		workspace.optionItems().forEach(option -> keys.add("OPTION_ITEM:" + option.optionItemId()));
		keys.retainAll(onMenuTargets(branchId));
		return Set.copyOf(keys);
	}

	@Override
	public Set<String> onMenuTargets(UUID branchId) {
		byte[] branch = UuidBinary.toBytes(branchId);
		Set<String> keys = new HashSet<>();
		this.jdbc.sql("""
				SELECT BIN_TO_UUID(p.id) FROM cat_branch_product_listing l JOIN cat_product p ON p.id = l.product_id
				WHERE l.branch_id = :branch AND l.availability_state <> 'NOT_AVAILABLE' AND p.status = 'ACTIVE'""")
			.param("branch", branch)
			.query(String.class)
			.list()
			.forEach(id -> keys.add("PRODUCT:" + id));
		this.jdbc.sql("""
				SELECT BIN_TO_UUID(v.id) FROM cat_branch_product_listing l
				JOIN cat_product p ON p.id = l.product_id
				JOIN cat_product_variant v ON v.product_id = p.id
				LEFT JOIN cat_branch_variant_listing vl ON vl.listing_id = l.id AND vl.variant_id = v.id
				WHERE l.branch_id = :branch AND l.availability_state <> 'NOT_AVAILABLE' AND p.status = 'ACTIVE'
				  AND v.status = 'ACTIVE' AND COALESCE(vl.availability_state, 'AVAILABLE') <> 'NOT_AVAILABLE'""")
			.param("branch", branch)
			.query(String.class)
			.list()
			.forEach(id -> keys.add("VARIANT:" + id));
		this.jdbc.sql("""
				SELECT BIN_TO_UUID(i.id) FROM cat_branch_option_item_listing ol
				JOIN cat_option_item i ON i.id = ol.option_item_id
				JOIN cat_option_group g ON g.id = i.option_group_id
				WHERE ol.branch_id = :branch AND ol.availability_state <> 'NOT_AVAILABLE'
				  AND i.status = 'ACTIVE' AND g.status = 'ACTIVE'""")
			.param("branch", branch)
			.query(String.class)
			.list()
			.forEach(id -> keys.add("OPTION_ITEM:" + id));
		return Set.copyOf(keys);
	}

}
