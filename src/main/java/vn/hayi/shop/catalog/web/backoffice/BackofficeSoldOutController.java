package vn.hayi.shop.catalog.web.backoffice;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import vn.hayi.shop.catalog.application.CatalogClient;
import vn.hayi.shop.catalog.application.SoldOutService;
import vn.hayi.shop.catalog.application.SoldOutWorkspaceService;
import vn.hayi.shop.catalog.application.SoldOutWorkspaceService.Stop;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.security.ClientInfo;
import vn.hayi.shop.platform.security.Permission;
import vn.hayi.shop.platform.security.RequiresPermission;
import vn.hayi.shop.platform.web.spec.backoffice.api.SoldOutApi;
import vn.hayi.shop.platform.web.spec.backoffice.model.AvailabilityStateDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.SoldOutActionInputDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.SoldOutActionResultDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.SoldOutAffectedProductDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.SoldOutTargetDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.SoldOutTargetTypeDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.SoldOutWorkspaceDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.SoldOutWorkspaceOptionItemDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.SoldOutWorkspaceProductDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.SoldOutWorkspaceVariantDto;
import vn.hayi.shop.shared.actor.ActorContext;

/**
 * The Sold-out workspace of a Branch (API 08 §3, Staff Ops §16.7). The {@code {branchId}} path variable puts each
 * request in that Branch's scope (M1); {@code SOLD_OUT_MANAGE} includes BARISTA (Decision G4).
 */
@RestController
class BackofficeSoldOutController implements SoldOutApi {

	private final SoldOutService soldOut;

	private final SoldOutWorkspaceService workspaces;

	private final HttpServletRequest request;

	BackofficeSoldOutController(SoldOutService soldOut, SoldOutWorkspaceService workspaces,
			HttpServletRequest request) {
		this.soldOut = soldOut;
		this.workspaces = workspaces;
		this.request = request;
	}

	@Override
	@RequiresPermission(Permission.SOLD_OUT_MANAGE)
	public ResponseEntity<SoldOutActionResultDto> applySoldOutAction(UUID branchId, SoldOutActionInputDto body,
			String xCsrfToken) {
		SoldOutTargetDto target = body.getTarget();
		SoldOutService.Result result = this.soldOut.act(branchId,
				new SoldOutService.Command(body.getAction().getValue(), target.getType().getValue(), target.getId(),
						target.getProductId(), body.getReason(),
						(body.getUntil() != null) ? body.getUntil().toInstant() : null),
				client());
		return ResponseEntity.ok(toDto(result));
	}

	@Override
	@RequiresPermission(Permission.SOLD_OUT_MANAGE)
	public ResponseEntity<SoldOutWorkspaceDto> getSoldOutWorkspace(UUID branchId) {
		SoldOutWorkspaceService.Workspace workspace = this.workspaces.read(branchId);
		return ResponseEntity.ok(new SoldOutWorkspaceDto(
				workspace.products()
					.stream()
					.map(p -> {
						Stop s = p.stop();
						return new SoldOutWorkspaceProductDto(p.productId(), p.name(),
								AvailabilityStateDto.fromValue(s.state()), utc(s.soldOutUntil()), s.reason(),
								s.stockShortage(), utc(s.changedAt()), s.changedByUserId(), s.changedBy());
					})
					.toList(),
				workspace.variants()
					.stream()
					.map(v -> {
						Stop s = v.stop();
						return new SoldOutWorkspaceVariantDto(v.productId(), v.productName(), v.variantId(),
								v.variantName(), AvailabilityStateDto.fromValue(s.state()), utc(s.soldOutUntil()),
								s.reason(), s.stockShortage(), utc(s.changedAt()), s.changedByUserId(), s.changedBy());
					})
					.toList(),
				workspace.optionItems()
					.stream()
					.map(o -> {
						Stop s = o.stop();
						return new SoldOutWorkspaceOptionItemDto(o.optionItemId(), o.name(), o.optionGroupId(),
								o.optionGroupName(), AvailabilityStateDto.fromValue(s.state()), utc(s.soldOutUntil()),
								s.reason(), s.stockShortage(), utc(s.changedAt()), s.changedByUserId(), s.changedBy(),
								o.affectedProductCount());
					})
					.toList(),
				workspace.derivedUnavailableProducts()
					.stream()
					.map(p -> new SoldOutAffectedProductDto(p.productId(), p.name(),
							SoldOutAffectedProductDto.CauseEnum.fromValue(p.cause())))
					.toList(),
				List.of()));
	}

	private static OffsetDateTime utc(Instant instant) {
		return (instant != null) ? instant.atOffset(ZoneOffset.UTC) : null;
	}

	private CatalogClient client() {
		ClientInfo client = ClientInfo.from(this.request);
		return new CatalogClient(ActorContext.staff(AuthenticatedSession.require().userId(), null),
				client.ipAddress(), client.userAgent());
	}

	private static SoldOutActionResultDto toDto(SoldOutService.Result result) {
		SoldOutTargetDto target = new SoldOutTargetDto(SoldOutTargetTypeDto.fromValue(result.targetType()),
				result.targetId());
		target.setProductId(result.productId());
		return new SoldOutActionResultDto(target, AvailabilityStateDto.fromValue(result.state()), result.heldState(),
				utc(result.soldOutUntil()), result.reason(), result.stockShortage(), utc(result.changedAt()),
				result.changedByUserId(),
				result.affectedProducts()
					.stream()
					.map(p -> new SoldOutAffectedProductDto(p.productId(), p.name(),
							SoldOutAffectedProductDto.CauseEnum.fromValue(p.cause())))
					.toList());
	}

}
