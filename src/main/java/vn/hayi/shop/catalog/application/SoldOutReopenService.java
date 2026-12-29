package vn.hayi.shop.catalog.application;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import vn.hayi.shop.audit.api.AuditEntry;
import vn.hayi.shop.audit.api.AuditSource;
import vn.hayi.shop.catalog.domain.BranchListingRepository;
import vn.hayi.shop.catalog.domain.BranchOptionItemListing;
import vn.hayi.shop.catalog.domain.BranchOptionItemListingRepository;
import vn.hayi.shop.catalog.domain.BranchProductListing;
import vn.hayi.shop.catalog.domain.SoldOutState;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.actor.ActorContext;

/**
 * Sold-out reopen (API 08 §3, Catalog §5.6, Decision AD5, BE #217): a {@code SOLD_OUT_UNTIL} stop whose end time has
 * come ends by itself at all three levels. On sale → {@code AVAILABLE}; off sale → no longer held, so listing it again
 * puts it on sale. Each change is audited as the job ({@code SOLD_OUT_EXPIRED}) and signalled like a Staff action.
 * The framework schedules it under a lock ({@code SoldOutReopenJob}).
 *
 * <p>
 * Each Product listing or option row is decided again in its own short transaction; one that Staff changed meanwhile
 * loses on its version and is left for the next run, so a run never undoes a newer action.
 */
@Service
public class SoldOutReopenService {

	static final String JOB = "sold-out-reopen";

	static final String AUDIT_ACTION = "SOLD_OUT_EXPIRED";

	private static final Logger LOG = LoggerFactory.getLogger(SoldOutReopenService.class);

	private final JdbcClient jdbc;

	private final BranchListingRepository listings;

	private final BranchOptionItemListingRepository optionListings;

	private final SoldOutService soldOut;

	private final TransactionTemplate transactions;

	private final Clock clock;

	SoldOutReopenService(JdbcClient jdbc, BranchListingRepository listings,
			BranchOptionItemListingRepository optionListings, SoldOutService soldOut,
			PlatformTransactionManager transactionManager, Clock clock) {
		this.jdbc = jdbc;
		this.listings = listings;
		this.optionListings = optionListings;
		this.soldOut = soldOut;
		this.transactions = new TransactionTemplate(transactionManager);
		this.clock = clock;
	}

	/** What one run reopened: Products and sizes (counted together) and options. */
	public record Result(int products, int variants, int optionItems) {
	}

	public Result run() {
		Instant now = this.clock.instant();
		LocalDateTime at = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
		int[] counts = new int[3];
		for (UUID listingId : due("""
				SELECT id FROM cat_branch_product_listing WHERE sold_out_until <= ?
				UNION
				SELECT listing_id FROM cat_branch_variant_listing WHERE sold_out_until <= ?
				""", at)) {
			int[] done = guarded(() -> this.transactions.execute(status -> reopenListing(listingId, now)),
					"listing " + listingId);
			if (done != null) {
				counts[0] += done[0];
				counts[1] += done[1];
			}
		}
		for (UUID[] key : dueOptions(at)) {
			Integer done = guarded(() -> this.transactions.execute(status -> reopenOption(key[0], key[1], now)),
					"option " + key[1] + " at " + key[0]);
			counts[2] += (done != null) ? done : 0;
		}
		return new Result(counts[0], counts[1], counts[2]);
	}

	/** {@code [product, sizes]} reopened on this listing. */
	private int[] reopenListing(UUID listingId, Instant now) {
		BranchProductListing listing = this.listings.findById(listingId).orElse(null);
		if (listing == null) {
			return new int[2];
		}
		SoldOutState before = listing.expire(now);
		boolean product = !before.equals(listing.soldOutState());
		List<BranchProductListing.ExpiredVariant> sizes = listing.expireVariants(now);
		if (!product && sizes.isEmpty()) {
			return new int[2];
		}
		BranchProductListing saved = this.listings.saveAndFlush(listing);
		if (product) {
			this.soldOut.record(entry("BRANCH_PRODUCT_LISTING", saved.getId()), "EXPIRED", saved.getBranchId(),
					"PRODUCT", saved.getProductId(), null, "BRANCH_PRODUCT_LISTING", saved.getId(), before,
					saved.soldOutState());
		}
		for (BranchProductListing.ExpiredVariant size : sizes) {
			this.soldOut.record(entry("BRANCH_PRODUCT_LISTING", saved.getId()), "EXPIRED", saved.getBranchId(),
					"VARIANT", size.variantId(), saved.getProductId(), "BRANCH_PRODUCT_LISTING", saved.getId(),
					size.before(), size.after());
		}
		return new int[] { product ? 1 : 0, sizes.size() };
	}

	private int reopenOption(UUID branchId, UUID itemId, Instant now) {
		BranchOptionItemListing listing = this.optionListings.findById(new BranchOptionItemListing.Key(branchId, itemId))
			.orElse(null);
		if (listing == null) {
			return 0;
		}
		SoldOutState before = listing.expire(now);
		if (before.equals(listing.soldOutState())) {
			return 0;
		}
		this.optionListings.saveAndFlush(listing);
		this.soldOut.record(entry("BRANCH_OPTION_ITEM_LISTING", itemId), "EXPIRED", branchId, "OPTION_ITEM", itemId,
				null, "BRANCH_OPTION_ITEM_LISTING", itemId, before, listing.soldOutState());
		return 1;
	}

	private static AuditEntry entry(String entityType, UUID entityId) {
		return AuditEntry.of(ActorContext.job(JOB), AuditSource.JOB, AUDIT_ACTION, entityType, entityId);
	}

	private Set<UUID> due(String sql, LocalDateTime at) {
		return Set.copyOf(this.jdbc.sql(sql)
			.params(at, at)
			.query((rs, n) -> UuidBinary.fromBytes(rs.getBytes(1)))
			.list());
	}

	private List<UUID[]> dueOptions(LocalDateTime at) {
		return this.jdbc.sql("SELECT branch_id, option_item_id FROM cat_branch_option_item_listing"
				+ " WHERE sold_out_until <= ?")
			.param(at)
			.query((rs, n) -> new UUID[] { UuidBinary.fromBytes(rs.getBytes(1)), UuidBinary.fromBytes(rs.getBytes(2)) })
			.list();
	}

	/**
	 * A row Staff changed meanwhile is left for the next run; a row that fails for another reason is logged and
	 * skipped, so it never keeps the other rows (or the options after the listings) from reopening.
	 */
	private static <T> T guarded(Supplier<T> work, String what) {
		try {
			return work.get();
		}
		catch (OptimisticLockingFailureException ex) {
			LOG.info("Sold-out reopen: {} changed meanwhile, left for the next run", what);
			return null;
		}
		catch (RuntimeException ex) {
			LOG.warn("Sold-out reopen: {} failed, skipped in this run", what, ex);
			return null;
		}
	}

}
