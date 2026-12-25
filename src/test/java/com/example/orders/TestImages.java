package com.example.orders;

import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Path;

/** Docker images the tests run, the same as compose.yaml. */
final class TestImages {

    /**
     * PostgreSQL 15 with PostGIS (V28) and pgvector (V30), built from ops/postgres/Dockerfile like compose does.
     * The image is kept after the run, so Docker's build cache makes later runs reuse it in seconds.
     */
    static final DockerImageName POSTGRES = DockerImageName.parse(
                    new ImageFromDockerfile("oip/postgis-pgvector:15-3.5", false)
                            .withFileFromPath(".", Path.of("ops/postgres"))
                            .get())
            .asCompatibleSubstituteFor("postgres");

    private TestImages() {}
}
