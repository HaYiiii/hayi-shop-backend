package vn.hayi.shop;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Counts the SQL statements the application prepares, JPA and {@code JdbcClient} alike, so a test can show that a
 * read makes a fixed number of queries. Wraps the {@link DataSource} bean; {@link StatementCounter#reset()} before the
 * measured call.
 */
@TestConfiguration(proxyBeanMethods = false)
public class StatementCounterConfiguration {

	private static final Set<String> STATEMENTS = Set.of("prepareStatement", "prepareCall", "createStatement");

	@Bean
	StatementCounter statementCounter() {
		return new StatementCounter();
	}

	@Bean
	static BeanPostProcessor countingDataSource(org.springframework.beans.factory.ObjectProvider<StatementCounter> counter) {
		return new BeanPostProcessor() {
			@Override
			public Object postProcessAfterInitialization(Object bean, String beanName) {
				if (!(bean instanceof DataSource dataSource)) {
					return bean;
				}
				return Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class },
						(proxy, method, args) -> {
							Object result = invoke(dataSource, method, args);
							return (result instanceof Connection connection)
									? counting(connection, counter.getObject()) : result;
						});
			}
		};
	}

	private static Connection counting(Connection connection, StatementCounter counter) {
		return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
				new Class<?>[] { Connection.class }, (proxy, method, args) -> {
					if (STATEMENTS.contains(method.getName())) {
						counter.count.incrementAndGet();
						if (args != null && args.length > 0 && args[0] instanceof String sql
								&& sql.stripLeading().regionMatches(true, 0, "select", 0, 6)) {
							counter.selects.incrementAndGet();
						}
					}
					return invoke(connection, method, args);
				});
	}

	private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
		try {
			return method.invoke(target, args);
		}
		catch (InvocationTargetException ex) {
			throw ex.getTargetException();
		}
	}

	/** The number of statements prepared since the last {@link #reset()}, on every thread. */
	public static class StatementCounter {

		private final AtomicInteger count = new AtomicInteger();

		private final AtomicInteger selects = new AtomicInteger();

		public void reset() {
			this.count.set(0);
			this.selects.set(0);
		}

		public int count() {
			return this.count.get();
		}

		/** The {@code SELECT}s among {@link #count()}. */
		public int selects() {
			return this.selects.get();
		}

	}

}
