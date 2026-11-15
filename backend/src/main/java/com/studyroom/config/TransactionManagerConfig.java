package com.studyroom.config;

import com.studyroom.common.persistence.AfterConnectionRelease;
import com.studyroom.common.persistence.ReleaseAwareJpaTransactionManager;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.transaction.autoconfigure.TransactionManagerCustomizers;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * The application's transaction manager: the JPA one Spring Boot would create, built the same way (its
 * customizers applied, so {@code spring.transaction.*} still holds), which also runs the work deferred
 * with {@link AfterConnectionRelease} once a committed transaction's connection is back in the pool.
 * Boot's own backs off when this one exists. Test slices that don't load it ({@code @DataJpaTest}) get
 * Boot's, where the deferred work simply runs at once.
 */
@Configuration(proxyBeanMethods = false)
class TransactionManagerConfig {

    @Bean
    PlatformTransactionManager transactionManager(ObjectProvider<TransactionManagerCustomizers> customizers) {
        ReleaseAwareJpaTransactionManager transactionManager = new ReleaseAwareJpaTransactionManager();
        customizers.ifAvailable(all -> all.customize(transactionManager));
        return transactionManager;
    }
}
