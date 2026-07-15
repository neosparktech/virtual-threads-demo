# Virtual Threads vs Platform Threads Demo

A small Spring Boot REST API (backed by embedded H2) built to *feel* the
performance difference between platform (OS) threads and virtual threads
(Project Loom, stable since Java 21).

Virtual threads only help when a request handler **blocks on I/O** and
concurrency is high - there's nothing to gain on fast, non-blocking work.
So the API exposes an endpoint that writes to H2 and then makes a real
HTTP call to a slow downstream API (httpbin's `/delay/5`, ~5s response),
and Tomcat's platform thread pool is pinned to 200 threads so the
difference under load is obvious and reproducible.

## Endpoints

- `GET /api/tasks` / `GET /api/tasks/{id}` / `POST /api/tasks` / `PUT /api/tasks/{id}` / `DELETE /api/tasks/{id}` - standard CRUD over the H2-backed `Task` entity.
- `GET /api/tasks/slow` - saves a `Task` row, calls the downstream `/delay/5` API (~5s), and returns the handling thread's name plus whether it's virtual. **This is the endpoint the load test hits.**
- `GET /api/tasks/thread-info` - quick manual check of the current thread type.
- `/h2-console` - H2 web console (JDBC URL `jdbc:h2:mem:tasksdb`).

## The slow downstream API

`/api/tasks/slow` needs something real to wait on. The base URL is the
`slow.api.base-url` property, which defaults to a **local httpbin container**:

```
docker run -d --name httpbin-local -p 8090:80 kennethreitz/httpbin
```

Don't point the load test at the public `https://httpbin.org`: it starts
shedding load (502s from its load balancer, 15-27s tail latencies) at only
~100 concurrent users, and that noise corrupts the comparison. The local
container runs the same code under gunicorn+gevent and handled 1000
concurrent delayed requests here with zero failures. (For a single manual
curl, the public site is fine: `--slow.api.base-url=https://httpbin.org`.)

## Build

```
./mvnw clean package
```

## Run: platform threads vs virtual threads, side by side

```
# Terminal 1 - platform threads, port 8080 (capped at 200 Tomcat threads)
java -jar target/virtual-threads-demo-0.0.1-SNAPSHOT.jar \
  --spring.threads.virtual.enabled=false --server.port=8080

# Terminal 2 - virtual threads, port 8081
java -jar target/virtual-threads-demo-0.0.1-SNAPSHOT.jar \
  --spring.threads.virtual.enabled=true --server.port=8081
```

Sanity check the switch actually took effect:

```
curl localhost:8080/api/tasks/thread-info   # -> http-nio-8080-exec-1 (virtual: false)
curl localhost:8081/api/tasks/thread-info   # -> VirtualThread[#123]/runnable@... (virtual: true)
```

And confirm the downstream call works end to end (~5s):

```
time curl localhost:8080/api/tasks/slow
```

## Load test with Locust

```
python3 -m venv .        # once, from the project root - avoids the
source bin/activate      # "externally-managed-environment" pip error on macOS
pip install locust
```

Staged ramp, headless (auto-stops, prints a summary table). Run each stage
against both ports and compare:

```
# Stage A - 100 users (below the 200-thread cap; expect a dead tie)
locust -f loadtest/locustfile.py --host=http://localhost:8080 --headless -u 100 -r 20 --run-time 90s
locust -f loadtest/locustfile.py --host=http://localhost:8081 --headless -u 100 -r 20 --run-time 90s

# Stage B - 500 users (past the cap; the split appears)
locust -f loadtest/locustfile.py --host=http://localhost:8080 --headless -u 500 -r 50 --run-time 120s
locust -f loadtest/locustfile.py --host=http://localhost:8081 --headless -u 500 -r 50 --run-time 120s

# Stage C - 1000 users (the full gap)
locust -f loadtest/locustfile.py --host=http://localhost:8080 --headless -u 1000 -r 100 --run-time 180s
locust -f loadtest/locustfile.py --host=http://localhost:8081 --headless -u 1000 -r 100 --run-time 180s
```

(`-u` = concurrent users, `-r` = spawn rate/s, `--run-time` = auto-stop.)
Or drop `--headless` and drive it from the web UI at http://localhost:8089.

### Measured results (5s downstream call, zero failures at every stage)

```
concurrent users    platform median    virtual median    platform reqs    virtual reqs
100                 5.0 s              5.0 s             1,680            1,680
500                 12.0 s             5.0 s             4,600            10,898
1000                25.0 s             5.0 s             7,000            33,839
```

- **Platform threads** follow the queueing arithmetic `(users / 200 threads) × 5s`
  almost exactly: 5s → 12s → 25s. Throughput caps at 200/5s = 40 req/s
  (measured ~39) no matter how many users arrive.
- **Virtual threads** stay pinned at the 5s floor (p99 5.2s even at 1000
  users) and pushed 4.8x the requests through the same box at 1000 users,
  because a blocked virtual thread releases its carrier (platform) thread
  instead of pinning it.

### Gotchas that will silently ruin the comparison

1. **HikariCP pool size.** Every request grabs a DB connection for the H2
   insert before it blocks. The default pool of 10 (and even 250) becomes
   the bottleneck at 1000 concurrent users and flattens both configurations
   equally. This project sets `spring.datasource.hikari.maximum-pool-size=1000`
   - size it to the concurrency you test with.
2. **The downstream API's own capacity.** A shared public service is a pool
   of unknown size in your benchmark path (see above re: httpbin.org).
3. **The load generator.** Firing N concurrent `curl` processes measures
   fork/exec overhead, not your server. Use a single-process tool (Locust).

The general lesson: virtual threads remove exactly one ceiling - Tomcat's
fixed thread pool. Whatever fixed-size pool is next-smallest (DB
connections, downstream capacity, the load tool) becomes the new ceiling,
silently. The full story is in [BLOG.md](BLOG.md).
