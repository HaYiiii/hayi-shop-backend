package vn.hayi.shop.identity.application;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.customer.api.CustomerProfiles;
import vn.hayi.shop.identity.domain.IdentifierType;
import vn.hayi.shop.identity.domain.LoginIdentifier;
import vn.hayi.shop.identity.domain.LoginIdentifierRepository;
import vn.hayi.shop.identity.domain.PhoneNumbers;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.RuleViolationsException;

/**
 * Finds a Customer by their login phone for Staff placing an order on their behalf (API 07 §2, API 04 §3.5 (e)).
 * Identity owns the phones, Customer the profiles. Exact match only: no fuzzy search, no listing.
 */
@Service
public class CustomerLookupService {

	private final LoginIdentifierRepository identifiers;

	private final CustomerProfiles customers;

	CustomerLookupService(LoginIdentifierRepository identifiers, CustomerProfiles customers) {
		this.identifiers = identifiers;
		this.customers = customers;
	}

	/** @param phone the E.164 login phone */
	public record Found(UUID customerId, String displayName, String phone) {
	}

	/**
	 * @throws RuleViolationsException {@code VALIDATION_FAILED} when {@code input} is not a Vietnamese phone
	 */
	@Transactional(readOnly = true)
	public Optional<Found> byPhone(String input) {
		String phone = PhoneNumbers.normalize(input)
			.orElseThrow(() -> new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
					List.of(new RuleViolationsException.Violation("phone", "PHONE_INVALID"))));
		return this.identifiers.findByTypeAndNormalizedValue(IdentifierType.PHONE, phone)
			.map(LoginIdentifier::getUserId)
			.flatMap(this.customers::findByUser)
			.map(customer -> new Found(customer.customerId(), customer.displayName(), phone));
	}

}
