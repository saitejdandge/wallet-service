# Local PostgreSQL Commands

These commands start PostgreSQL in Docker for local development.

## Start PostgreSQL

Make sure Docker is running, then create the container:

```bash
docker run -d \
  --name wallet-postgres \
  -e POSTGRES_USER=wallet \
  -e POSTGRES_PASSWORD=wallet \
  -e POSTGRES_DB=wallet \
  -p 5432:5432 \
  postgres:16-alpine
```

The database is available at:

```text
jdbc:postgresql://localhost:5432/wallet
```

## Check the container

```bash
docker ps
docker logs wallet-postgres
```

Wait until the logs say that PostgreSQL is ready to accept connections.

## Connect to PostgreSQL

Open a PostgreSQL shell inside the container:

```bash
docker exec -it wallet-postgres psql -U wallet -d wallet
```

Useful SQL:

```sql
\dt
\d accounts
SELECT * FROM accounts;
\q
```

Run one SQL command without opening an interactive shell:

```bash
docker exec wallet-postgres \
  psql -U wallet -d wallet \
  -c "SELECT * FROM accounts;"
```

## Run the wallet service against PostgreSQL

From the `wallet-service` directory:

```bash
./gradlew run \
  --args="-P:postgres.url=jdbc:postgresql://localhost:5432/wallet -P:postgres.user=wallet -P:postgres.password=wallet"
```

The service uses the connection pool and connects to PostgreSQL instead of embedded H2.

## Stop and start the container

Stop it without deleting the data:

```bash
docker stop wallet-postgres
```

Start the same container again:

```bash
docker start wallet-postgres
```

## Delete the container

This removes the container and all data stored inside it:

```bash
docker rm -f wallet-postgres
```

Run the `docker run` command again to create a fresh database.

These credentials are for local development only:

```text
User:     wallet
Password: wallet
Database: wallet
Port:     5432
```
