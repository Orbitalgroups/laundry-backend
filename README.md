# Laundora backend

Spring Boot 3 REST API for the Laundora marketplace. The frontend repository serves the public site and all four browser interfaces, and proxies requests under `/api/v1/` to this service.

## Build and run

Install Java 21 or newer. The Maven Wrapper downloads the pinned Maven version on first use. On Windows, use `mvnw.cmd`.

```sh
./mvnw verify
java -jar target/laundry-0.1.0.jar
```

The local API defaults to `http://127.0.0.1:8080`. Its health endpoint is `/api/v1/configuration`. For the browser interfaces, use the frontend site.

## Swagger UI

Open `/swagger-ui.html` on the backend origin. To verify the deployment, expand
`GET /api/v1/configuration`, select **Try it out**, and click **Execute**.
A running instance returns HTTP 200 and its public feature flags.

The OpenAPI JSON is at `/v3/api-docs`. To try protected operations, first call
`POST /api/v1/auth/login`, copy the returned `token`, and paste it into **Authorize**.
Set `ORBITALS_API_DOCS_ENABLED=false` to disable both documentation endpoints.

## Customer location preferences

Read and update the signed-in customer's profile at `GET /api/v1/customer/profile`
and `POST /api/v1/customer/profile`. Send only fields you want to change:

```json
{"firstName":"Alex","lastName":"Morgan","location":{"state":"TX","area":"Dallas","zip":"75201"}}
```

`GET /api/v1/laundries?page=0&size=20` uses the saved state and area and returns bookable
laundries with `total` and `hasNext`. Use `q` to search and `zip` to narrow results to one ZIP code. Supply `state` or
`area` to override a preference for one request. An empty query parameter omits
that filter. An empty location value in a profile update clears the saved preference.
State uses a two-letter code. ZIP+4 matches by the first five digits. An area can
match the storefront's city or service district. Older locations can supply city,
state and ZIP using a comma-separated US address. Storefront updates also accept
explicit `city`, `state`, and `postalCode` values.

## Rider registration and job eligibility

New rider accounts include contact and address details. Once approved, riders
can see or claim jobs in their registered city and state. Back Office
assignments use the same rules. A leg's laundry and customer stops must both
be in the area. Use complete US addresses with city, state, and ZIP on orders
so the service can identify each stop.

Existing riders whose accounts predate state registration use the legacy
service-district rules.

## Configuration

| Environment variable | Purpose | Default |
| --- | --- | --- |
| `SERVER_PORT` | Local HTTP port | `8080` |
| `ORBITALS_BIND` | Listen address | `127.0.0.1` |
| `ORBITALS_DB_URL` | JDBC connection URL | `jdbc:h2:file:./data/orbitals` |
| `ORBITALS_DB_USER` | Database username | `sa` |
| `ORBITALS_DB_PASSWORD` | Database password | Empty for local H2 |
| `ORBITALS_ADMIN_EMAIL` | Email for the initial platform operator | Unset |
| `ORBITALS_ADMIN_PASSWORD` | Password for the initial platform operator | Unset |
| `ORBITALS_DEMO_ENABLED` | Enable local demo sessions | `false` |
| `ORBITALS_EMAIL_ENABLED` | Enable transactional email with SMTP configured | `false` |

For staging, set the JDBC URL to `jdbc:postgresql://<private-host>:5432/<database>` and provide the database credentials and initial operator credentials through the host's secret settings. Partner approval is managed in the back office. Payments and payouts are simulated.

## Container

```sh
docker build -t laundora-backend .
docker run --rm -p 127.0.0.1:8080:8080 laundora-backend
```

The image listens on all container interfaces and honors the hosting provider's `PORT` variable. The health-check path is `/api/v1/configuration`. Use PostgreSQL or a mounted data volume for persistence.

## Tests

`./mvnw test` runs the backend integration tests against isolated in-memory H2 databases. Coverage includes partner registration and approval, role restrictions, order fulfilment, competing rider claims, settlement, and the email outbox.
