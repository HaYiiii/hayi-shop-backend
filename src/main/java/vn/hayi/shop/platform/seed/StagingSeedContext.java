package vn.hayi.shop.platform.seed;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** What the steps of one staging seed run share: the settings and the ids earlier steps found or created. */
public final class StagingSeedContext {

	/** The Owner's user id, put by Identity first (steps that need a Staff actor use it). */
	public static final String OWNER_USER = "ownerUserId";

	/** The seeded Branch. */
	public static final String BRANCH = "branchId";

	private final StagingSeedProperties properties;

	private final Map<String, UUID> ids = new HashMap<>();

	StagingSeedContext(StagingSeedProperties properties) {
		this.properties = properties;
	}

	public StagingSeedProperties properties() {
		return this.properties;
	}

	public void put(String key, UUID id) {
		this.ids.put(key, id);
	}

	/** @throws IllegalStateException when no earlier step put it */
	public UUID require(String key) {
		UUID id = this.ids.get(key);
		if (id == null) {
			throw new IllegalStateException("Staging seed: no " + key + " from an earlier step");
		}
		return id;
	}

}
