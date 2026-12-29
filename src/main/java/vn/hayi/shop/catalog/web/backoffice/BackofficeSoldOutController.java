package vn.hayi.shop.catalog.web.backoffice;

import java.time.ZoneOffset;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import vn.hayi.shop.catalog.application.CatalogClient;
import vn.hayi.shop.catalog.application.SoldOutService;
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
import vn.hayi.shop.shared.actor.ActorContext;

/**
 * The Sold-out workspace of a Branch (API 08 §3, Staff Ops §16.7). The {@code {branchId}} path variable puts each
 * request in that Branch's scope (M1); {@code SOLD_OUT_MANAGE} includes BARISTA (Decision G4).
 */
@RestController
class BackofficeSoldOutController implements SoldOutApi {

	private final SoldOutService soldOut;

	private final HttpServletRequest request;

	BackofficeSoldOutController(SoldOutService soldOut, HttpServletRequest request) {
		this.soldOut = soldOut;
		this.request = request;
	}

	@Override
	@RequiresPermission(Permission.SOLD_OUT_MANAGE)
	public ResponseEntity<SoldOutActionResultDto> applySoldOutAction(UUID branchId, SoldOutActionInputDto body,
			String xCsrfToken) {
		SoldOutTargetDto target = body.getTarget();
		SoldOutService.Result result = this.soldOut.act(branchId,
				new SoldOutService.Command(body.getAction().getValue(), target.getType().getValue(), target.getId(),
						target.getProductId(), body.getReason()),
				client());
		return ResponseEntity.ok(toDto(result));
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
				result.reason(), result.stockShortage(),
				(result.changedAt() != null) ? result.changedAt().atOffset(ZoneOffset.UTC) : null,
				result.changedByUserId(),
				result.affectedProducts()
					.stream()
					.map(p -> new SoldOutAffectedProductDto(p.productId(), p.name(),
							SoldOutAffectedProductDto.CauseEnum.fromValue(p.cause())))
					.toList());
	}

}
