package vn.hayi.shop.promotion.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.audit.api.AuditEntry;
import vn.hayi.shop.audit.api.AuditRecorder;
import vn.hayi.shop.audit.api.AuditSource;
import vn.hayi.shop.branch.api.BranchDirectory;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.promotion.api.PromotionOrderLabels;
import vn.hayi.shop.promotion.domain.PromotionErrorCode;
import vn.hayi.shop.promotion.domain.PromotionRepository;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.contact.PhoneMask;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.staff.api.StaffProfiles;

/**
 * The usage log of a Promotion and its manual restore (API 11 §1.2, BE #263). The restore gives back what a cancel
 * gives back, under the same Promotion row lock, so a cancel and a manual restore of one use never both count.
 */
@Service
public class PromotionUsageLog {

	static final int MAX_REASON = 500;

	private final JdbcClient jdbc;

	private final PromotionRepository promotions;

	private final PromotionUsageService usage;

	private final PromotionOrderLabels orders;

	private final BranchDirectory branches;

	private final StaffProfiles staff;

	private final AuditRecorder audit;

	private final Clock clock;

	PromotionUsageLog(JdbcClient jdbc, PromotionRepository promotions, PromotionUsageService usage,
			PromotionOrderLabels orders, BranchDirectory branches, StaffProfiles staff, AuditRecorder audit,
			Clock clock) {
		this.jdbc = jdbc;
		this.promotions = promotions;
		this.usage = usage;
		this.orders = orders;
		this.branches = branches;
		this.staff = staff;
		this.audit = audit;
		this.clock = clock;
	}

	/**
	 * One row of the log.
	 * @param source {@code ORDER_CANCEL} or {@code MANUAL} for a {@code RESTORE}, {@code null} for a {@code CONSUME}
	 * @param restorable a {@code CONSUME} with no {@code RESTORE} yet
	 */
	public record Entry(UUID usageId, Instant occurredAt, String action, String source, long discountAmount,
			String couponCode, UUID orderId, String orderCode, String recipientName, String recipientPhoneMasked,
			UUID branchId, String branchName, UUID restoredById, String restoredByName, String reason,
			boolean restorable) {
	}

	public record Page(List<Entry> items, int number, int size, long totalElements, int totalPages) {
	}

	/** Who restores by hand, for the Audit. */
	public record Actor(UUID userId, String ipAddress, String userAgent) {
	}

	/**
	 * Newest first; {@code orderId} {@code null} = every Order.
	 * @param branchIds the caller's Branches, {@code null} = every Branch: rows of other Branches are left out, and
	 * counted out, so an Order of another Branch gives an empty page (API README §3.1)
	 */
	@Transactional(readOnly = true)
	public Page list(UUID promotionId, UUID orderId, Set<UUID> branchIds, int page, int size) {
		requirePromotion(promotionId);
		if (branchIds != null && branchIds.isEmpty()) {
			return new Page(List.of(), page, size, 0, 0);
		}
		byte[] promotion = UuidBinary.toBytes(promotionId);
		byte[] order = (orderId != null) ? UuidBinary.toBytes(orderId) : null;
		boolean every = branchIds == null;
		List<byte[]> branches = every ? List.of(new byte[16])
				: branchIds.stream().map(UuidBinary::toBytes).toList();
		long total = this.jdbc
			.sql("SELECT COUNT(*) FROM prm_promotion_usage WHERE promotion_id = :promotion"
					+ " AND (:order IS NULL OR order_id = :order) AND (:every OR branch_id IN (:branches))")
			.param("promotion", promotion)
			.param("order", order)
			.param("every", every)
			.param("branches", branches)
			.query(Long.class)
			.single();
		List<Row> rows = this.jdbc.sql(SELECT + """
				WHERE u.promotion_id = :promotion AND (:order IS NULL OR u.order_id = :order)
				  AND (:every OR u.branch_id IN (:branches))
				ORDER BY u.occurred_at DESC, u.id DESC
				LIMIT :size OFFSET :offset""")
			.param("promotion", promotion)
			.param("order", order)
			.param("every", every)
			.param("branches", branches)
			.param("size", size)
			.param("offset", (long) page * size)
			.query(PromotionUsageLog::row)
			.list();
		int pages = (int) ((total + size - 1) / size);
		return new Page(entries(rows), page, size, total, pages);
	}

	/**
	 * Gives the Order's use of the Promotion back, whatever its cancellation policy or the Order's status.
	 * @return the {@code RESTORE} entry: the new one, or the one already there (nothing changes, no second Audit)
	 * @throws DomainException {@code PROMOTION_NOT_FOUND}, {@code PROMOTION_REASON_REQUIRED},
	 * {@code PROMOTION_USAGE_NOT_FOUND}
	 */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public Entry restore(UUID promotionId, UUID orderId, String reason, Actor actor) {
		requirePromotion(promotionId);
		String why = (reason != null) ? reason.strip() : "";
		if (why.isEmpty()) {
			throw new DomainException(PromotionErrorCode.PROMOTION_REASON_REQUIRED,
					"A manual restore needs a reason");
		}
		this.usage.lock(promotionId);
		List<PromotionUsageService.Consumed> consumed = this.usage.consumedBy(orderId, promotionId);
		if (consumed.isEmpty()) {
			throw new DomainException(PromotionErrorCode.PROMOTION_USAGE_NOT_FOUND,
					"Order " + orderId + " did not use Promotion " + promotionId);
		}
		Instant now = this.clock.instant();
		if (this.usage.restore(consumed.getFirst(), now, actor.userId(), why)) {
			this.audit.record(AuditEntry
				.of(ActorContext.staff(actor.userId(), null), AuditSource.BACKOFFICE_WEB, "PROMOTION_USAGE_RESTORE",
						"PROMOTION", promotionId)
				.withBranch(consumed.getFirst().branchId())
				.withNewValue(Map.of("orderId", orderId.toString(), "discountAmount",
						consumed.getFirst().discountAmount()))
				.withReason(why)
				.withClient(actor.ipAddress(), actor.userAgent()));
		}
		Row restored = this.jdbc.sql(SELECT + """
				WHERE u.promotion_id = :promotion AND u.order_id = :order AND u.usage_action = 'RESTORE'""")
			.param("promotion", UuidBinary.toBytes(promotionId))
			.param("order", UuidBinary.toBytes(orderId))
			.query(PromotionUsageLog::row)
			.single();
		return entries(List.of(restored)).getFirst();
	}

	private void requirePromotion(UUID promotionId) {
		if (!this.promotions.existsById(promotionId)) {
			throw new DomainException(PromotionErrorCode.PROMOTION_NOT_FOUND, "Promotion " + promotionId + " not found");
		}
	}

	private static final String SELECT = """
			SELECT u.id, u.occurred_at, u.usage_action, u.discount_amount, c.code AS coupon_code, u.order_id,
			       u.branch_id, u.restored_by_user_id, u.restore_reason,
			       (u.usage_action = 'CONSUME' AND NOT EXISTS (SELECT 1 FROM prm_promotion_usage r
			          WHERE r.promotion_id = u.promotion_id AND r.order_id = u.order_id
			            AND r.usage_action = 'RESTORE')) AS restorable
			FROM prm_promotion_usage u
			LEFT JOIN prm_coupon_code c ON c.id = u.coupon_code_id
			""";

	private record Row(UUID id, Instant occurredAt, String action, long discountAmount, String couponCode,
			UUID orderId, UUID branchId, UUID restoredBy, String reason, boolean restorable) {
	}

	private static Row row(ResultSet rs, int n) throws SQLException {
		byte[] by = rs.getBytes("restored_by_user_id");
		return new Row(UuidBinary.fromBytes(rs.getBytes("id")), rs.getTimestamp("occurred_at").toInstant(),
				rs.getString("usage_action"), rs.getLong("discount_amount"), rs.getString("coupon_code"),
				UuidBinary.fromBytes(rs.getBytes("order_id")), UuidBinary.fromBytes(rs.getBytes("branch_id")),
				(by != null) ? UuidBinary.fromBytes(by) : null, rs.getString("restore_reason"),
				rs.getBoolean("restorable"));
	}

	/** The rows with their Order, Branch and Staff labels, one lookup each. */
	private List<Entry> entries(List<Row> rows) {
		Map<UUID, PromotionOrderLabels.OrderLabel> orders = this.orders
			.labels(rows.stream().map(Row::orderId).toList());
		Map<UUID, BranchDirectory.BranchLabel> branches = this.branches
			.labels(new HashSet<>(rows.stream().map(Row::branchId).toList()));
		Set<UUID> staffIds = new HashSet<>();
		rows.stream().map(Row::restoredBy).filter(id -> id != null).forEach(staffIds::add);
		Map<UUID, String> names = staffIds.isEmpty() ? Map.of() : this.staff.fullNames(staffIds);
		return rows.stream().map(row -> {
			PromotionOrderLabels.OrderLabel order = orders.get(row.orderId());
			BranchDirectory.BranchLabel branch = branches.get(row.branchId());
			String source = "RESTORE".equals(row.action()) ? ((row.restoredBy() != null) ? "MANUAL" : "ORDER_CANCEL")
					: null;
			return new Entry(row.id(), row.occurredAt(), row.action(), source, row.discountAmount(), row.couponCode(),
					row.orderId(), (order != null) ? order.orderCode() : null,
					(order != null) ? order.recipientName() : null,
					(order != null && order.recipientPhone() != null) ? PhoneMask.mask(order.recipientPhone()) : null,
					row.branchId(), (branch != null) ? branch.name() : null, row.restoredBy(),
					(row.restoredBy() != null) ? names.get(row.restoredBy()) : null, row.reason(), row.restorable());
		}).toList();
	}

}
