from locust import HttpUser, task, between


class SlowEndpointUser(HttpUser):
    """Hammers the blocking /api/tasks/slow endpoint.

    Point --host at the platform-thread instance (port 8080) or the
    virtual-thread instance (port 8081) to compare their behavior under load.
    """

    wait_time = between(0, 0.1)

    @task
    def call_slow_endpoint(self):
        self.client.get("/api/tasks/slow", name="/api/tasks/slow")
