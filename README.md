# singular-keycloak-database-federation


### This branch builds against Keycloak 12.0.3 (WildFly).

The incident patch was also compiled and tested against Keycloak 12.0.2 with Java 11 API targeting. Actual Java 11/WildFly deployment validation is still required. See [the incident analysis](INCIDENT_ANALYSIS.md) for the changes, multi-realm tests, compatibility limitations, DEV validation, and rollback procedure.


Keycloak User Storage SPI for Relational Databases (Keycloak User Federation, supports postgresql, mysql, oracle and mysql).

- Keycloak User federation provider with SQL
- Keycloak User federation using existing database
- Keycloak  database user provider
- Keycloak MSSQL Database Integration 
- Keycloak SQL Server Database Integration 
- Keycloak Oracle Database Integration 
- Keycloak Postgres Database Integration 
- Keycloak blowfish bcrypt support



## Usage

    Fully compatible with Singular Studio NOCODE. See https://www.studio.opensingular.com/
    

## Configuration

Keycloak User Federation Screen Shot

![Sample Screenshot](screen.png)

There is a new configuration that allows keycloak to remove a user entry from its local database (this option has no effect on the source database). It can be useful when you need to reload user data.
This option can be configured by the following switch:

![Sample Screenshot](deleteuser.png)

## Multi-realm usage

Use one User Federation provider instance per realm. Each realm should keep its own provider configuration, including JDBC URL, credentials, and SQL queries.

If multiple realms are backed by different databases or schemas, configure each realm with its own provider instance that points directly to that realm's data source. The plugin does not inject the Keycloak realm into your SQL queries automatically.

If you need multiple realms to share the same physical database, the configured SQL queries must enforce the right realm or tenant boundary themselves.

## Limitations

    - Do not allow user information update, including password update
    - Do not supports user roles our groups

## Custom attributes

Just add a mapper to client mappers with the same name as the returned column alias in your queries.Use mapper type "User Attribute". See the example below:
    
![Sample Screenshot 2](screen2.png)


## Build

    - mvn clean package

## CI/CD release

The repository includes a GitHub Actions workflow in `.github/workflows/release.yml`.

- Pushes to `main` and pull requests run a Maven build and upload the `dist` artifacts as a workflow artifact.
- Pushes to `main` also create and push the next Git tag automatically using the Maven version from `pom.xml` as the `major.minor` base and incrementing the patch number.
- Pushing a tag named like `v2.3.1`, including tags created by the workflow, runs the release build and creates a GitHub release.
- The GitHub release uploads `dist/singular-user-storage-provider.ear`, which contains `singular-user-storage-provider.jar` at the EAR root, dependency JARs under `lib/`, and `META-INF/application.xml` configured with `library-directory` set to `lib`.

Example release command:

    git tag v2.3.1
    git push origin v2.3.1

## Deployment

For Keycloak 12/WildFly, use your existing approved EAR deployment process, not the Quarkus `/providers` directory or `kc.sh` commands. Maven builds the provider JAR; the GitHub Actions workflow assembles the EAR separately.

Validate the complete EAR in DEV before replacing a production deployment. In particular, inspect the bundled Hibernate libraries and WildFly classloading against the versions actually deployed. This patch does not change those runtime dependency versions or the EAR layout.

## For futher information see:
    - https://github.com/keycloak/keycloak/issues/9833
    - https://www.keycloak.org/docs/latest/server_development/#packaging-and-deployment
    
    

