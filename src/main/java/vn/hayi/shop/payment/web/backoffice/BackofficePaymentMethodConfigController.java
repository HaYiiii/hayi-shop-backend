package vn.hayi.shop.payment.web.backoffice;

import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import vn.hayi.shop.payment.api.PaymentMethodConfigs.EffectivePaymentMethod;
import vn.hayi.shop.payment.api.PaymentMethodConfigs.QrReceiverInfo;
import vn.hayi.shop.payment.application.PaymentMethodConfigInput;
import vn.hayi.shop.payment.application.PaymentMethodConfigService;
import vn.hayi.shop.payment.application.PaymentMethodConfigView;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.security.ClientInfo;
import vn.hayi.shop.platform.security.Permission;
import vn.hayi.shop.platform.security.RequiresPermission;
import vn.hayi.shop.platform.security.RequiresStepUp;
import vn.hayi.shop.platform.web.VersionTags;
import vn.hayi.shop.platform.web.spec.backoffice.api.PaymentMethodConfigsApi;
import vn.hayi.shop.platform.web.spec.backoffice.model.PaymentDepositDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PaymentMethodConfigDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PaymentMethodConfigInputDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PaymentMethodConfigListDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PrepaymentRequirementDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.QrReceiverDto;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;

/** Backoffice payment method config endpoints (API 05 §3.5); maps the generated contract. */
@RestController
class BackofficePaymentMethodConfigController implements PaymentMethodConfigsApi {

	private final PaymentMethodConfigService configs;

	private final HttpServletRequest request;

	BackofficePaymentMethodConfigController(PaymentMethodConfigService configs, HttpServletRequest request) {
		this.configs = configs;
		this.request = request;
	}

	@Override
	@RequiresPermission(Permission.PAYMENT_VIEW)
	public ResponseEntity<PaymentMethodConfigListDto> listPaymentMethodConfigs(UUID branchId) {
		return ResponseEntity.ok(new PaymentMethodConfigListDto(
				this.configs.list(branchId).stream().map(BackofficePaymentMethodConfigController::toDto).toList()));
	}

	/** {@code PAYMENT_CONFIG_MANAGE} is action S (API 01-security §7): a fresh step-up first. */
	@Override
	@RequiresPermission(Permission.PAYMENT_CONFIG_MANAGE)
	@RequiresStepUp
	public ResponseEntity<PaymentMethodConfigDto> replacePaymentMethodConfig(UUID branchId, String method,
			PaymentMethodConfigInputDto body, String ifMatch, String xCsrfToken) {
		ExpectedVersion expected = VersionTags.require(ifMatch);
		ClientInfo client = ClientInfo.from(this.request);
		PaymentMethodConfigView config = this.configs.replace(branchId, method, toInput(body), expected,
				ActorContext.staff(AuthenticatedSession.require().userId(), null), client.ipAddress(),
				client.userAgent());
		return ResponseEntity.ok().eTag(VersionTags.of(config.version())).body(toDto(config));
	}

	private static PaymentMethodConfigInput toInput(PaymentMethodConfigInputDto body) {
		PaymentDepositDto deposit = body.getDeposit();
		QrReceiverDto receiver = body.getQrReceiver();
		return new PaymentMethodConfigInput(body.getOrderType(), body.getIsEnabled(),
				body.getPrepaymentRequirement().getValue(), (deposit != null) ? deposit.getType().getValue() : null,
				(deposit != null) ? deposit.getValue() : null, body.getDueMinutes(), body.getReviewGraceMinutes(),
				body.getTransactionTtlMinutes(), (receiver != null)
						? new QrReceiverInfo(receiver.getBankCode(), receiver.getAccountNo(), receiver.getAccountName())
						: null);
	}

	private static PaymentMethodConfigDto toDto(PaymentMethodConfigView view) {
		EffectivePaymentMethod config = view.config();
		QrReceiverInfo receiver = config.qrReceiver();
		return new PaymentMethodConfigDto(PaymentMethodConfigDto.MethodEnum.fromValue(config.method()), null,
				config.enabled(), PrepaymentRequirementDto.fromValue(config.prepaymentRequirement()),
				(config.depositType() != null)
						? new PaymentDepositDto(PaymentDepositDto.TypeEnum.fromValue(config.depositType()),
								config.depositValue())
						: null,
				config.dueMinutes(), config.reviewGraceMinutes(), config.transactionTtlMinutes(),
				(receiver != null) ? new QrReceiverDto(receiver.bankCode(), receiver.accountNo(), receiver.accountName())
						: null,
				view.version());
	}

}
