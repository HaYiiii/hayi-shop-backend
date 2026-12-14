package vn.hayi.shop.payment.application;

import java.time.Clock;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.audit.api.AuditEntry;
import vn.hayi.shop.audit.api.AuditRecorder;
import vn.hayi.shop.audit.api.AuditSource;
import vn.hayi.shop.branch.api.BranchDirectory;
import vn.hayi.shop.payment.api.PaymentMethodConfigs;
import vn.hayi.shop.payment.domain.Deposit;
import vn.hayi.shop.payment.domain.DepositType;
import vn.hayi.shop.payment.domain.PaymentErrorCode;
import vn.hayi.shop.payment.domain.PaymentMethod;
import vn.hayi.shop.payment.domain.PaymentMethodConfig;
import vn.hayi.shop.payment.domain.PaymentMethodConfigRepository;
import vn.hayi.shop.payment.domain.PaymentMethodRules;
import vn.hayi.shop.payment.domain.PrepaymentRequirement;
import vn.hayi.shop.payment.domain.QrReceiver;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.error.RuleViolationsException;
import vn.hayi.shop.shared.error.RuleViolationsException.Violation;

/**
 * Reads and replaces a Branch's payment method configs (API 05 §3.5). A method not saved yet is its default at version
 * 0; saving it creates it at version 1, and a concurrent first save loses on the unique key with
 * {@code VERSION_CONFLICT}. Every change is audited in the same transaction.
 */
@Service
public class PaymentMethodConfigService implements PaymentMethodConfigs {

	/** What the MVP configures, in the order it is listed; {@code COD} comes with Delivery (Phase 3). */
	static final List<PaymentMethod> CONFIGURABLE = List.of(PaymentMethod.PAY_AT_STORE,
			PaymentMethod.MANUAL_QR_TRANSFER);

	private static final String UNIQUE_KEY = "uk_pay_payment_method_config__branch_method_type";

	private final PaymentMethodConfigRepository configs;

	private final BranchDirectory branches;

	private final AuditRecorder audit;

	private final Clock clock;

	PaymentMethodConfigService(PaymentMethodConfigRepository configs, BranchDirectory branches, AuditRecorder audit,
			Clock clock) {
		this.configs = configs;
		this.branches = branches;
		this.audit = audit;
		this.clock = clock;
	}

	/** Every configurable method, saved or still the default. */
	@Transactional(readOnly = true)
	public List<PaymentMethodConfigView> list(UUID branchId) {
		this.branches.requireExists(branchId);
		return views(branchId);
	}

	@Override
	@Transactional(readOnly = true)
	public List<EffectivePaymentMethod> effective(UUID branchId) {
		return views(branchId).stream().map(PaymentMethodConfigView::config).toList();
	}

	/** A plain read: Create Order prices inside its own transaction (T1), the preview inside a read-only one. */
	@Override
	public List<PaymentQuote> quotes(UUID branchId, long payableAmount) {
		Map<PaymentMethod, PaymentMethodRules> rules = rulesInForce(branchId);
		return CONFIGURABLE.stream().map(method -> {
			PaymentMethodRules rule = rules.get(method);
			return new PaymentQuote(method.name(), rule.enabled(), rule.prepaymentRequirement().name(),
					rule.requiredPrepayment(payableAmount),
					(method == PaymentMethod.MANUAL_QR_TRANSFER) ? rule.dueMinutes() : null);
		}).toList();
	}

	/**
	 * Every configurable method's rules in force at the Branch: saved, or still the default. Public so a call through
	 * the transactional proxy reaches the target; a plain read in the caller's transaction (T1 for Create Order).
	 */
	public Map<PaymentMethod, PaymentMethodRules> rulesInForce(UUID branchId) {
		Map<PaymentMethod, PaymentMethodRules> saved = new EnumMap<>(PaymentMethod.class);
		this.configs.findByBranchIdAndOrderTypeIsNull(branchId)
			.forEach(config -> saved.put(config.getMethod(), config.rules()));
		CONFIGURABLE.forEach(method -> saved.putIfAbsent(method, PaymentMethodRules.defaultsFor(method)));
		return saved;
	}

	/**
	 * Replaces one method's config if it is still at {@code expected}; {@code "v0"} creates it. Unchanged rules keep
	 * the version and are not audited.
	 */
	@Transactional
	public PaymentMethodConfigView replace(UUID branchId, String method, PaymentMethodConfigInput input,
			ExpectedVersion expected, ActorContext actor, String ipAddress, String userAgent) {
		this.branches.requireExists(branchId);
		PaymentMethod configured = configurable(method, input.orderType());
		this.branches.requireConfigurable(branchId);
		PaymentMethodRules rules = rules(input).validated(configured);
		Optional<PaymentMethodConfig> existing = this.configs.findByBranchIdAndMethodAndOrderTypeIsNull(branchId,
				configured);
		expected.verify(existing.map(PaymentMethodConfig::getVersion).orElse(0L));
		PaymentMethodRules previous = existing.map(PaymentMethodConfig::rules)
			.orElse(PaymentMethodRules.defaultsFor(configured));
		PaymentMethodConfig config;
		if (existing.isEmpty()) {
			if (rules.equals(previous)) {
				return view(configured, previous, 0);
			}
			config = PaymentMethodConfig.create(branchId, configured, rules, this.clock.instant());
		}
		else {
			config = existing.get();
			if (!config.replace(rules, this.clock.instant())) {
				return view(config);
			}
		}
		save(config);
		List<Map<String, Object>> diff = rules.diffFrom(previous);
		this.audit.record(AuditEntry.of(actor, AuditSource.BACKOFFICE_WEB, "PAYMENT_CONFIG_UPDATE",
				"PAYMENT_METHOD_CONFIG", config.getId())
			.withBranch(branchId)
			.withOldValue(diff.get(0))
			.withNewValue(diff.get(1))
			.withClient(ipAddress, userAgent));
		return view(config);
	}

	private List<PaymentMethodConfigView> views(UUID branchId) {
		Map<PaymentMethod, PaymentMethodConfig> saved = this.configs.findByBranchIdAndOrderTypeIsNull(branchId)
			.stream()
			.collect(Collectors.toMap(PaymentMethodConfig::getMethod, Function.identity()));
		return CONFIGURABLE.stream()
			.map(method -> (saved.containsKey(method)) ? view(saved.get(method))
					: view(method, PaymentMethodRules.defaultsFor(method), 0))
			.toList();
	}

	/** The contract's enums carry only these names, so {@code valueOf} cannot fail on a parsed request. */
	private static PaymentMethodRules rules(PaymentMethodConfigInput input) {
		Deposit deposit = (input.depositType() != null)
				? new Deposit(DepositType.valueOf(input.depositType()), input.depositValue()) : null;
		QrReceiverInfo receiver = input.qrReceiver();
		return new PaymentMethodRules(input.enabled(), PrepaymentRequirement.valueOf(input.prepaymentRequirement()),
				deposit, input.dueMinutes(), input.reviewGraceMinutes(), input.transactionTtlMinutes(),
				(receiver != null) ? new QrReceiver(receiver.bankCode(), receiver.accountNo(), receiver.accountName())
						: null);
	}

	/** The path's method and the body's order type, both checked as rule violations, not malformed requests. */
	private static PaymentMethod configurable(String method, String orderType) {
		Optional<PaymentMethod> parsed = CONFIGURABLE.stream()
			.filter(candidate -> candidate.name().equals(method))
			.findFirst();
		List<Violation> violations = new ArrayList<>();
		if (parsed.isEmpty()) {
			violations.add(new Violation("method", "NOT_SUPPORTED"));
		}
		if (orderType != null) {
			violations.add(new Violation("orderType", "NOT_SUPPORTED"));
		}
		if (!violations.isEmpty()) {
			throw new RuleViolationsException(PaymentErrorCode.PAYMENT_CONFIG_INVALID, violations);
		}
		return parsed.get();
	}

	private void save(PaymentMethodConfig config) {
		try {
			this.configs.saveAndFlush(config);
		}
		catch (DataIntegrityViolationException ex) {
			String message = NestedExceptionUtils.getMostSpecificCause(ex).getMessage();
			if (message != null && message.contains(UNIQUE_KEY)) {
				throw new DomainException(CommonErrorCode.VERSION_CONFLICT,
						"Concurrent first save of " + config.getMethod() + " at " + config.getBranchId());
			}
			throw ex;
		}
	}

	private static PaymentMethodConfigView view(PaymentMethodConfig config) {
		return view(config.getMethod(), config.rules(), config.getVersion());
	}

	private static PaymentMethodConfigView view(PaymentMethod method, PaymentMethodRules rules, long version) {
		return new PaymentMethodConfigView(new EffectivePaymentMethod(method.name(), rules.enabled(),
				rules.prepaymentRequirement().name(), (rules.deposit() != null) ? rules.deposit().type().name() : null,
				(rules.deposit() != null) ? rules.deposit().value() : null, rules.dueMinutes(),
				rules.reviewGraceMinutes(), rules.transactionTtlMinutes(),
				(rules.qrReceiver() != null) ? new QrReceiverInfo(rules.qrReceiver().bankCode(),
						rules.qrReceiver().accountNo(), rules.qrReceiver().accountName()) : null),
				version);
	}

}
