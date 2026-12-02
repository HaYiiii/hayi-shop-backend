package vn.hayi.shop.order.domain;

/**
 * Who placed an Order (ERD 07 {@code ord_order.source}): the Customer on the web, or Staff on the Customer's behalf
 * (API 04 §3.5). {@code ADMIN} = the caller may place orders on behalf at every Branch (store-wide role).
 */
public enum OrderSource {

	CUSTOMER_WEB("CUSTOMER"), STAFF("STAFF"), ADMIN("STAFF");

	private final String persona;

	OrderSource(String persona) {
		this.persona = persona;
	}

	/** The actor persona of the first timeline step. */
	public String persona() {
		return this.persona;
	}

}
