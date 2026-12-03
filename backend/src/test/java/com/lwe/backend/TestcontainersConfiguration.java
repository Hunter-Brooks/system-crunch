package com.lwe.backend;

import java.nio.file.Path;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Uses the same PostgreSQL image as docker-compose (PostGIS and pgvector), built from infra/postgres.
 */
@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {

	@Bean
	@ServiceConnection
	PostgreSQLContainer postgresContainer() throws Exception {
		Path dockerfile = Path.of("..", "infra", "postgres", "Dockerfile").toAbsolutePath().normalize();
		String image = new ImageFromDockerfile().withDockerfile(dockerfile).get();
		return new PostgreSQLContainer(DockerImageName.parse(image).asCompatibleSubstituteFor("postgres"));
	}

}
