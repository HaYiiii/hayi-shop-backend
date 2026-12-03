package vn.hayi.shop.order.application;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;

/**
 * Bulk = orchestration over the single semantic command (Staff Ops §16.9, API 04 §3.2 Bulk): each Order is validated
 * and run on its own, in a transaction of its own, so one failure never rolls back the others (not globally atomic).
 * The caller's permission for the command at the Branch is checked once, before; every per-order guard is the single
 * command's.
 */
@Service
public class BulkOrderCommandService {

	private final OrderCommandService commands;

	private final TransactionTemplate perOrder;

	BulkOrderCommandService(OrderCommandService commands, PlatformTransactionManager transactions) {
		this.commands = commands;
		this.perOrder = new TransactionTemplate(transactions);
		this.perOrder.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		this.perOrder.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
	}

	/** @param code the Problem {@code code} of a failed Order; {@code null} when it succeeded */
	public record Result(UUID orderId, boolean succeeded, String code) {
	}

	/** Runs {@code command} on each Order in the given order; the results keep that order. */
	public List<Result> execute(UUID branchId, List<UUID> orderIds, OrderCommandService.Command command,
			OrderCommandService.Input input, UUID userId) {
		List<Result> results = new ArrayList<>();
		for (UUID orderId : orderIds) {
			try {
				this.perOrder.executeWithoutResult(
						status -> this.commands.execute(branchId, orderId, command, input, null, userId));
				results.add(new Result(orderId, true, null));
			}
			catch (DomainException ex) {
				results.add(new Result(orderId, false, ex.code().name()));
			}
			catch (ConcurrencyFailureException ex) {
				// Lost to another change of the same Order (O5); the others go on.
				results.add(new Result(orderId, false, CommonErrorCode.CONCURRENT_MODIFICATION.name()));
			}
		}
		return List.copyOf(results);
	}

}
