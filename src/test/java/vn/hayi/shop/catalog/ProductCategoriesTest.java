package vn.hayi.shop.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import vn.hayi.shop.catalog.api.ProductCategories;

/** A Product's Categories for Promotion targets: its primary Category and that Category's parent (Decision BU4). */
class ProductCategoriesTest extends BranchMenuTestSupport {

	@Autowired
	ProductCategories categories;

	@Test
	void aProductIsInItsPrimaryCategoryAndItsParentAndAnUnknownOneIsLeftOut() throws Exception {
		String drinks = category(null);
		String tea = category(drinks);
		Product matcha = product(tea, 50000);
		Product water = product(drinks, 10000);
		UUID unknown = UUID.randomUUID();

		Map<UUID, Set<UUID>> found = this.categories.categoriesOf(
				List.of(UUID.fromString(matcha.id()), UUID.fromString(water.id()), unknown));

		assertThat(found).containsOnlyKeys(UUID.fromString(matcha.id()), UUID.fromString(water.id()));
		assertThat(found.get(UUID.fromString(matcha.id()))).containsExactlyInAnyOrder(UUID.fromString(tea),
				UUID.fromString(drinks));
		assertThat(found.get(UUID.fromString(water.id()))).containsExactly(UUID.fromString(drinks));
		assertThat(this.categories.categoriesOf(List.of())).isEmpty();
	}

}
