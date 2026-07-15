Title: Sluggish Partner API? A Real Benchmark of Java Virtual Threads Under Blocking Load

Subtitle: A Spring Boot benchmark with Locust — including the hidden bottlenecks that hid the result, and what finally made virtual threads 5x faster.

—

1. Why are we doing this?

Every backend service eventually ends up waiting on something slower than itself: a partner API that takes seconds to answer, a payment gateway, a legacy SOAP service, a slow database query. While your code waits, the thread handling that request is doing nothing — but on the classic Java model it still occupies one of a fixed pool of OS threads. Tomcat defaults to 200 of them. User number 201 waits in line, even though your CPU is idle.

Java 21 made virtual threads stable, and the promise is direct: blocked threads become nearly free, so waiting on slow I/O no longer burns a scarce resource. You flip one Spring Boot property and the 200-thread ceiling disappears.

That's the theory. I didn't want to read about it — I wanted to measure it on my own machine, with a real REST API, a real database write, and a real slow downstream call. This post is that experiment, including the parts where my measurements were wrong, because those turned out to be the most instructive parts.

2. What are we doing?

We build one small REST API and run it twice — identical jar, identical endpoint, identical load — changing exactly one thing between runs:

    # run 1: classic platform threads (Tomcat's 200-thread pool)
    java -jar app.jar --spring.threads.virtual.enabled=false --server.port=8080

    # run 2: virtual threads
    java -jar app.jar --spring.threads.virtual.enabled=true  --server.port=8081

The endpoint under test does the two things a real service does: real database I/O, then a long blocking wait on a downstream dependency:

    @GetMapping("/slow")
    public Map<String, Object> slow() {
        Task saved = taskRepository.save(new Task("slow-task", false));   // real H2 write
        slowApiClient.get().uri("/delay/5").retrieve().toBodilessEntity(); // real HTTP call, ~5s
        Thread current = Thread.currentThread();
        return Map.of(
                "taskId", saved.getId(),
                "thread", current.toString(),
                "virtual", current.isVirtual());
    }

It even reports back which kind of thread served the request, so you can verify the toggle is really doing something:

    curl localhost:8080/api/tasks/thread-info
    → Thread[#39,http-nio-8080-exec-1,5,main]            (platform)

    curl localhost:8081/api/tasks/thread-info
    → VirtualThread[#42,tomcat-handler-0]/runnable@...   (virtual)

Then we point a load generator at each port, ramp up concurrent users past the 200-thread ceiling, and compare median latency and requests per second.

3. Tech stack used

    Java 21 (Temurin)          - first LTS with stable virtual threads
    Spring Boot 4.1.0          - spring.threads.virtual.enabled toggle, embedded Tomcat
    Spring Data JPA + H2       - real (in-memory) database writes on every request
    HikariCP                   - JDBC connection pool (a main character in this story)
    RestClient + JDK HttpClient - the outbound call to the slow downstream API
    httpbin (/delay/n)         - the "sluggish partner API": responds after n seconds
    Locust                     - Python load-testing tool; thousands of concurrent
                                 users from one process, live web UI at :8089
    Maven                      - build

The entire load test definition is this:

    from locust import HttpUser, task, between

    class SlowEndpointUser(HttpUser):
        wait_time = between(0, 0.1)

        @task
        def call_slow_endpoint(self):
            self.client.get("/api/tasks/slow", name="/api/tasks/slow")

4. Running the stages

The downstream "sluggish partner API" is httpbin's /delay/5 — a real HTTP endpoint that responds after 5 seconds — running as a local container (why local and not the public httpbin.org is bottleneck #4 in section 5):

    docker run -p 8090:80 kennethreitz/httpbin
    java -jar app.jar --slow.api.base-url=http://localhost:8090 ...

The benchmark ramps both instances through three concurrency stages, with pass/fail criteria set in advance: failure rate must stay under 1%, and medians must be stable within a stage. Every run below came back with zero failures.

Each stage is one Locust command per port, run headless (no web UI; ramps up, runs for a fixed time, prints a stats table, exits). The parameters: -u = peak concurrent users, -r = users spawned per second until the peak, --run-time = total duration.

Stage A — 100 users. This is below the 200-thread cap, so both setups should behave the same. If they don't, the test itself is broken.

    locust -f loadtest/locustfile.py --host=http://localhost:8080 --headless -u 100 -r 20 --run-time 90s
    locust -f loadtest/locustfile.py --host=http://localhost:8081 --headless -u 100 -r 20 --run-time 90s

    Stage A: 100 users, spawn 20/s, 90s
    platform : median 5.0 s | 1,680 requests | 0 failures
    virtual  : median 5.0 s | 1,680 requests | 0 failures

Identical, down to the request count. Both sit at the 5s floor. Below the thread ceiling, virtual threads buy you nothing — as expected.

Stage B — 500 users (2.5x past the cap): the split appears.

    locust -f loadtest/locustfile.py --host=http://localhost:8080 --headless -u 500 -r 50 --run-time 120s
    locust -f loadtest/locustfile.py --host=http://localhost:8081 --headless -u 500 -r 50 --run-time 120s

    Stage B: 500 users, spawn 50/s, 120s
    platform : median 12.0 s | 4,600 requests  | 0 failures
    virtual  : median  5.0 s | 10,898 requests | 0 failures

Platform threads now queue: 500 users over 200 threads means each thread works through ~2.5 requests back-to-back, predicting (500/200) × 5s = 12.5s — measured 12.0s. Virtual threads don't budge off the 5s floor, and push 2.4x the requests through the same box in the same two minutes.

Stage C — 1000 users (5x past the cap): the full gap.

    locust -f loadtest/locustfile.py --host=http://localhost:8080 --headless -u 1000 -r 100 --run-time 180s
    locust -f loadtest/locustfile.py --host=http://localhost:8081 --headless -u 1000 -r 100 --run-time 180s

    Stage C: 1000 users, spawn 100/s, 180s
    platform : median 25.0 s | 7,000 requests  | 0 failures
    virtual  : median  5.0 s | 33,839 requests | 0 failures

Platform threads walk further up the queueing staircase: (1000/200) × 5s = 25s predicted, 25.0s measured. A request now waits through four strangers' 5-second calls before a thread even picks it up. Virtual threads: still 5.0s median, p99 of 5.2s, and 4.8x the throughput. A mid-run CPU check during this stage showed the machine ~69% idle — the gap is the thread model, not resource exhaustion.

All three stages in one table:

    concurrent users    platform median    virtual median    platform reqs    virtual reqs
    100  (Stage A)      5.0 s              5.0 s             1,680            1,680
    500  (Stage B)      12.0 s             5.0 s             4,600            10,898
    1000 (Stage C)      25.0 s             5.0 s             7,000            33,839

5. Bottlenecks and how we fixed it

This is the heart of the post. The clean staircase in section 4 was not the first thing I measured — it was roughly the fifth. Four times on the way there, something other than the thing being measured capped the results, and each time both configurations degraded equally, making it look like virtual threads "don't work." Getting to a trustworthy Stage A/B/C meant finding and removing these one by one.

Bottleneck #1: the load generator itself. My very first attempt didn't even use a load tool — just 300 concurrent curl commands from a shell loop. Both configurations came back identical, because spawning 300 curl processes costs the OS seconds of fork/exec overhead, burying the signal I was looking for. The load generator was the bottleneck. Fix: a single-process load tool (Locust) that multiplexes thousands of users over shared connections.

Bottleneck #2: HikariCP's default 10 connections. Early Locust runs (against a 100ms simulated delay) reported bizarre 9-10 second medians — for both thread models. Every request does a DB insert before it blocks, and that insert needs a pooled JDBC connection. Default pool size: 10. So 500 concurrent requests queued for 10 connections — and that queue, not Tomcat's thread pool, dominated latency for both thread models identically. Fix: spring.datasource.hikari.maximum-pool-size=250, comfortably above Tomcat's 200-thread cap. With that fixed, real signal appeared: platform 460ms vs virtual 350ms median at 1000 users.

Bottleneck #3: 250 wasn't enough either. When I raised the simulated blocking time to ~1 second, platform threads behaved exactly as queueing math predicts (5000ms median at 1000 users) — but virtual threads sat at 4000ms instead of the ~1000ms floor they should ride. Same bottleneck, different scale: once virtual threads removed the 200-thread ceiling, all 1000 requests could genuinely run concurrently... and all 1000 wanted a DB connection (however briefly) from a pool of 250. The ceiling I'd just removed was instantly replaced by the next one downstream. Fix: pool sized to the actual concurrency (1000). Virtual-thread latency collapsed to the floor (1000ms median, throughput tripled).

Bottleneck #4: the public API's own capacity. To make the partner API real, I first pointed the endpoint at the public httpbin.org — which promptly started shedding load with 502 Bad Gateway responses at just ~100 concurrent users, with 15-27s tail latencies. Fair enough: it's a free shared service, and a shared service you don't control is a pool of unknown size. If it's in your benchmark path, it's part of your benchmark. Fix: run the same API locally in Docker, where its capacity is known — which is the setup Stage A/B/C ran against, and why those stages came back with zero failures.

The pattern, and the actual thesis of this post: virtual threads remove exactly one bottleneck — the fixed-size request-thread pool. Every other fixed-size pool in the request path (DB connections, HTTP client pools, downstream capacity, even your load generator) is still there, and whichever one is smallest becomes your new ceiling, silently. If your virtual-threads benchmark looks flat, don't conclude the theory is wrong — go hunting for the smaller pool.

6. Result analysis

Final head-to-head — identical workload (real DB write + real ~5s HTTP call to the sluggish partner API), 1000 concurrent users, every other bottleneck removed:

    Median latency (lower is better)
    platform  ████████████████████████████████████████  25.0 s
    virtual   ████████                                    5.0 s   (5x lower)

    Throughput (higher is better)
    virtual   ████████████████████████████████████████  ~188 req/s  (33,839 reqs in 3 min)
    platform  ████████                                    ~39 req/s  ( 7,000 reqs in 3 min)

How to read it:

- Platform threads hit a hard, predictable wall. Median latency = (concurrent users / 200 threads) × blocking time — 25 seconds at 1000 users, measured exactly. It's not a gradual degradation — it's arithmetic. Double the users past the ceiling, double the latency. And the throughput cap is the same arithmetic from the other side: 200 threads / 5s each = 40 req/s max; measured ~39.
- Virtual threads ride at the floor. Median latency ≈ the blocking time itself — the wait you'd pay with a single user — held at 1000 concurrent users, p99 of 5.2s. Throughput scales with offered load instead of thread count: 4.8x more requests through the same box in the same 3 minutes. At 1000 users the virtual instance was limited by the load generator, not the server.
- The win is workload-shaped, not universal. ~0% at low concurrency (Stage A was a dead tie), ~24% when requests block briefly (100ms), 5x when they block for seconds at 1000 users (Stage C). The longer your handlers wait and the more of them wait at once, the bigger the payoff. CPU-bound services should expect nothing.
- Zero code changes. The application code is identical in both runs — one property flips the model. That risk/reward ratio is the practical takeaway: if your service spends its life waiting on a sluggish partner API, this is the cheapest 5x you will ever buy.

Reproduce it: build the project, start the local httpbin container, start both instances, run Locust against each port, and watch the two medians diverge as you push users past 200. Full setup in the repo's README.
