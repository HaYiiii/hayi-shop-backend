package vn.hayi.shop.platform.seed;

/**
 * One module's part of the staging seed (BE #198). Each module seeds its own data through its own services, so module
 * boundaries hold; steps run in {@link #order()} and pass ids through the {@link StagingSeedContext}. A step must be
 * idempotent: what it would create and already exists is found and left as it is.
 */
public interface StagingSeedStep {

	/** Lower runs first: owner 0, Branch 10, pickup 20, payment 30, menu 40, staff 50. */
	int order();

	void seed(StagingSeedContext context);

}
