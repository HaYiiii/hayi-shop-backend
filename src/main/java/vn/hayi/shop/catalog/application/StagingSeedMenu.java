package vn.hayi.shop.catalog.application;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.platform.seed.StagingSeedContext;
import vn.hayi.shop.platform.seed.StagingSeedStep;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;

/**
 * Catalog's part of the staging seed (BE #198): a Category "Cà phê" and three ACTIVE Products, each with an M and an L
 * Variant, on sale ({@code AVAILABLE}) at the seeded Branch at their base prices. A Category or Product that exists by
 * its slug or code is reused; a listing the Branch already has is left as it is.
 */
@Component
class StagingSeedMenu implements StagingSeedStep {

	static final String CATEGORY_SLUG = "uat-ca-phe";

	/** product code, slug, name, price of M (L is 10 000 more) */
	static final List<Object[]> PRODUCTS = List.of(new Object[] { "UAT-CF-SUA", "uat-ca-phe-sua", "Cà phê sữa", 35_000L },
			new Object[] { "UAT-BAC-XIU", "uat-bac-xiu", "Bạc xỉu", 39_000L },
			new Object[] { "UAT-TRA-DAO", "uat-tra-dao", "Trà đào cam sả", 45_000L });

	private final CategoryService categories;

	private final ProductService products;

	private final BranchListingService listings;

	private final JdbcClient jdbc;

	StagingSeedMenu(CategoryService categories, ProductService products, BranchListingService listings,
			JdbcClient jdbc) {
		this.categories = categories;
		this.products = products;
		this.listings = listings;
		this.jdbc = jdbc;
	}

	@Override
	public int order() {
		return 40;
	}

	@Override
	public void seed(StagingSeedContext context) {
		UUID branch = context.require(StagingSeedContext.BRANCH);
		CatalogClient client = new CatalogClient(
				ActorContext.staff(context.require(StagingSeedContext.OWNER_USER), null), null, "staging-seed");
		UUID category = idOf("SELECT id FROM cat_category WHERE slug = ?", CATEGORY_SLUG);
		if (category == null) {
			category = this.categories.create(new NewCategory(CATEGORY_SLUG, "Cà phê", null, null), client)
				.categoryId();
		}
		for (Object[] product : PRODUCTS) {
			String code = (String) product[0];
			UUID productId = idOf("SELECT id FROM cat_product WHERE product_code = ?", code);
			if (productId == null) {
				long price = (Long) product[3];
				ProductView created = this.products.create(new NewProduct(code, (String) product[1],
						(String) product[2], "STANDARD", category, null, null,
						List.of(new NewProduct.Variant(code + "-M", "M", price, true),
								new NewProduct.Variant(code + "-L", "L", price + 10_000L, false))),
						client);
				productId = this.products.activate(created.productId(), null, client).productId();
			}
			if (idOf("SELECT id FROM cat_branch_product_listing WHERE branch_id = ? AND product_id = ?", branch,
					productId) == null) {
				this.listings.put(branch, productId, "AVAILABLE", new ExpectedVersion(0), client);
			}
		}
	}

	private UUID idOf(String sql, Object... params) {
		JdbcClient.StatementSpec statement = this.jdbc.sql(sql);
		for (Object param : params) {
			statement = statement.param((param instanceof UUID uuid) ? UuidBinary.toBytes(uuid) : param);
		}
		return statement.query((rs, row) -> UuidBinary.fromBytes(rs.getBytes(1))).optional().orElse(null);
	}

}
