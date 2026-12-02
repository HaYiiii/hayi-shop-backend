package vn.hayi.shop.identity.web.backoffice;

import java.util.Optional;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import vn.hayi.shop.identity.application.CustomerLookupService;
import vn.hayi.shop.platform.security.AccessDecision;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.security.Permission;
import vn.hayi.shop.platform.security.PermissionEvaluator;
import vn.hayi.shop.platform.security.RequiresPermission;
import vn.hayi.shop.platform.web.spec.backoffice.api.CustomersApi;
import vn.hayi.shop.platform.web.spec.backoffice.model.CustomerLookupDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.CustomerLookupListDto;
import vn.hayi.shop.shared.contact.PhoneMask;

/**
 * Customer lookup for Staff (API 07 §2): by exact phone, for an order on behalf (API 04 §3.5 (e)). The full phone only
 * with {@code CUSTOMER_PII_VIEW} (API README §10).
 */
@RestController
class BackofficeCustomerController implements CustomersApi {

	private final CustomerLookupService lookup;

	private final PermissionEvaluator permissions;

	BackofficeCustomerController(CustomerLookupService lookup, PermissionEvaluator permissions) {
		this.lookup = lookup;
		this.permissions = permissions;
	}

	@Override
	@RequiresPermission(Permission.CUSTOMER_VIEW)
	public ResponseEntity<CustomerLookupListDto> findCustomersByPhone(String phone) {
		// Customers belong to no Branch, so PII is checked "anywhere" here; Order screens check it at their Branch.
		boolean pii = this.permissions.evaluate(AuthenticatedSession.require().userId(), Permission.CUSTOMER_PII_VIEW,
				Optional.empty()) == AccessDecision.GRANTED;
		return ResponseEntity.ok(new CustomerLookupListDto(this.lookup.byPhone(phone)
			.map(found -> new CustomerLookupDto(found.customerId(), found.displayName(), PhoneMask.mask(found.phone()),
					pii ? PhoneMask.national(found.phone()) : null))
			.stream()
			.toList()));
	}

}
