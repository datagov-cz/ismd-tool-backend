# ISMD Tool Backend

Backend of the ISMD tool ("popisujeme"): editing of vocabularies (slovníky)
and their concepts according to OFN, diagrams, validation and publication of
open data.

| Part | Technology |
|---|---|
| Application | Spring Boot 4, Java 17, served at `/popisujeme` |
| Metadata, users, diagrams, outbox | PostgreSQL 17, Liquibase migrations |
| RDF data | Apache Jena 5.6 / Fuseki (TDB2 + Lucene text index) |
| Authentication | Keycloak (OAuth2 resource server); CAAIS as optional IdP |
| External sources | NKD, NKOD, RPP (SPARQL), e-Sbírka (REST or SPARQL), ISMD validator, ISMD AI service |

## Quick start (backend on the host)

Requires JDK 17+ and Docker.

```bash
docker compose up -d      # PostgreSQL :5432, Keycloak :8080, Fuseki :3030
./mvnw spring-boot:run    # profile "local" by default
```

`spring-boot:run` also starts `docker-compose.yml` by itself (Spring Boot
Docker Compose support), so the first command is optional.

- API: http://localhost:8081/popisujeme
- Swagger UI: http://localhost:8081/popisujeme/swagger-ui.html
- Fuseki UI: http://localhost:3030 (no login in the local compose setup)
- Keycloak admin: http://localhost:8080 (realm `ismd`)

All ports are bound to `127.0.0.1`. Local credentials are in
`docker-compose.yml` and `application-local.properties`.

To run the whole backend in Docker without a JDK (frontend developers), see
[docker-instructions.md](docker-instructions.md).

```bash
./mvnw test      # unit + integration tests (Testcontainers needs Docker)
./mvnw verify    # + JaCoCo coverage gate
```

## Documentation

Setup and operations
- [Local development setup](docs/LOCAL_DEVELOPMENT_SETUP.md)
- [Running in Docker](docker-instructions.md)
- [Environment variables](docs/ENVIRONMENT_VARIABLES.md)
- [Keycloak setup](docs/KEYCLOAK_SETUP.md)
- [Testing and CI pitfalls](docs/TESTING_CI_PITFALLS.md)
- [Rate limiting handover](docs/RATE_LIMITING_HANDOVER.md) (built, not merged)

Data and storage
- [Database schema (PostgreSQL)](docs/DATABASE_SCHEMA.md)
- [RDF schema in Jena TDB2](docs/JENA_TDB2_RDF_SCHEMA.md)
- [PostgreSQL ↔ TDB2 consistency](docs/PG_TDB2_CONSISTENCY.md) ([CS](docs/PG_TDB2_CONSISTENCY_CS.md))
- [Migration rollback audit](docs/MIGRATION_ROLLBACK_AUDIT.md)

Features
- [Search](docs/SEARCH_FEATURE_ARCHITECTURE.md)
- [e-Sbírka law search and versions](docs/ESBIRKA_LAW_SEARCH_AND_VERSIONS.md)
- [NKD local copy (snapshot)](docs/NKD_LOCAL_COPY_SNAPSHOT.md)
- [Diagram layer](docs/DIAGRAM_LAYER.md) ([CS](docs/DIAGRAM_LAYER_CS.md)), [API](docs/DIAGRAM_LAYER_API.md) ([CS](docs/DIAGRAM_LAYER_API_CS.md))
- [Open data publication](docs/DATA_EXPORT.md) ([CS](docs/DATA_EXPORT_CS.md))

Code and decisions
- [Class structure rules](docs/CLASS_STRUCTURE.md)
- [Decision records](docs/decision-records/README.md)
- Workflow pages (`docs/workflows/*.html`): concept and vocabulary validation
  paths, upload via validator conversion, working-copy sync, delete/rename
  cascades, RDF writes without user input

## License

[EUPL 1.2](LICENSE.md)
