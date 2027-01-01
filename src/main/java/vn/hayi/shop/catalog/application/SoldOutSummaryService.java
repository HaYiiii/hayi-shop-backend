package vn.hayi.shop.catalog.application;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;

import vn.hayi.shop.catalog.api.SoldOutSummaries;

/** {@link SoldOutSummaries} read from the Sold-out workspace, so both follow one rule. */
@Service
class SoldOutSummaryService implements SoldOutSummaries {

	private final SoldOutWorkspaceService workspaces;

	SoldOutSummaryService(SoldOutWorkspaceService workspaces) {
		this.workspaces = workspaces;
	}

	@Override
	public Set<String> stoppedTargets(UUID branchId) {
		SoldOutWorkspaceService.Workspace workspace = this.workspaces.read(branchId);
		Set<String> keys = new HashSet<>();
		workspace.products().forEach(product -> keys.add("PRODUCT:" + product.productId()));
		workspace.variants().forEach(variant -> keys.add("VARIANT:" + variant.variantId()));
		workspace.optionItems().forEach(option -> keys.add("OPTION_ITEM:" + option.optionItemId()));
		return Set.copyOf(keys);
	}

}
