package io.liveklass.enrollment.support;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.mysql.MySQLContainer;

@ActiveProfiles("test")
@SpringBootTest
@AutoConfigureMockMvc
@Import(MySqlIntegrationTest.ContainerConfiguration.class)
public abstract class MySqlIntegrationTest {

    @TestConfiguration(proxyBeanMethods = false)
    public static class ContainerConfiguration {

        @Bean
        @ServiceConnection
        MySQLContainer mysqlContainer() {
            return new MySQLContainer("mysql:8.4.10")
                    .withDatabaseName("liveklass_test")
                    .withUsername("liveklass")
                    .withPassword("test-liveklass")
                    .withCommand(
                            "--default-time-zone=+00:00",
                            "--character-set-server=utf8mb4",
                            "--collation-server=utf8mb4_0900_ai_ci"
                    );
        }

        @Bean
        @ServiceConnection(name = "redis")
        GenericContainer<?> redisContainer() {
            return new GenericContainer<>("redis:7.4.10-alpine")
                    .withExposedPorts(6379);
        }
    }
}
