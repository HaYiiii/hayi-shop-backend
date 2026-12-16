package vn.hayi.shop.platform.jobs;

import javax.sql.DataSource;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import net.javacrumbs.shedlock.core.DefaultLockingTaskExecutor;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;

/**
 * ShedLock on MySQL (Outbox/Jobs §20.9; table {@code shedlock}, ERD 16). Lock times come from the database clock,
 * so instances with skewed clocks still agree.
 */
@Configuration(proxyBeanMethods = false)
class JobsConfiguration {

	@Bean
	LockProvider jobLockProvider(DataSource dataSource) {
		return new JdbcTemplateLockProvider(JdbcTemplateLockProvider.Configuration.builder()
			.withJdbcTemplate(new JdbcTemplate(dataSource))
			.withTableName("shedlock")
			.usingDbTime()
			.build());
	}

	@Bean
	Jobs jobs(LockProvider jobLockProvider) {
		return new Jobs(new DefaultLockingTaskExecutor(jobLockProvider));
	}

}
