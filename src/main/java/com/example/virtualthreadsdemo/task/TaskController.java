package com.example.virtualthreadsdemo.task;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

@RestController
@RequestMapping("/api/tasks")
public class TaskController {

	private final TaskRepository taskRepository;
	private final RestClient slowApiClient;

	public TaskController(TaskRepository taskRepository,
			@Value("${slow.api.base-url}") String slowApiBaseUrl) {
		this.taskRepository = taskRepository;

		HttpClient httpClient = HttpClient.newBuilder()
				.connectTimeout(Duration.ofSeconds(5))
				.build();
		JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
		requestFactory.setReadTimeout(Duration.ofSeconds(60));
		this.slowApiClient = RestClient.builder()
				.baseUrl(slowApiBaseUrl)
				.requestFactory(requestFactory)
				.build();
	}

	@GetMapping
	public List<Task> findAll() {
		return taskRepository.findAll();
	}

	@GetMapping("/{id}")
	public ResponseEntity<Task> findById(@PathVariable Long id) {
		return taskRepository.findById(id)
				.map(ResponseEntity::ok)
				.orElseGet(() -> ResponseEntity.notFound().build());
	}

	@PostMapping
	public Task create(@RequestBody Task task) {
		return taskRepository.save(new Task(task.getTitle(), task.isDone()));
	}

	@PutMapping("/{id}")
	public ResponseEntity<Task> update(@PathVariable Long id, @RequestBody Task update) {
		return taskRepository.findById(id)
				.map(existing -> {
					existing.setTitle(update.getTitle());
					existing.setDone(update.isDone());
					return ResponseEntity.ok(taskRepository.save(existing));
				})
				.orElseGet(() -> ResponseEntity.notFound().build());
	}

	@DeleteMapping("/{id}")
	public ResponseEntity<Void> delete(@PathVariable Long id) {
		if (!taskRepository.existsById(id)) {
			return ResponseEntity.notFound().build();
		}
		taskRepository.deleteById(id);
		return ResponseEntity.noContent().build();
	}

	/**
	 * Hammered by the load test. Writes to H2 (real I/O) then makes a real HTTP
	 * call to httpbin's /delay/5 (~5s response; base URL is configurable - the
	 * public httpbin.org sheds load with 502s at ~100 concurrent users, so the
	 * load test targets a local container instead). This simulates a slow
	 * downstream call - the kind of work where virtual threads and platform
	 * threads behave very differently under load.
	 */
	@GetMapping("/slow")
	public Map<String, Object> slow() {
		Task saved = taskRepository.save(new Task("slow-task", false));
		slowApiClient.get().uri("/delay/5").retrieve().toBodilessEntity();
		Thread current = Thread.currentThread();
		return Map.of(
				"taskId", saved.getId(),
				"thread", current.toString(),
				"virtual", current.isVirtual());
	}

	@GetMapping("/thread-info")
	public Map<String, Object> threadInfo() {
		Thread current = Thread.currentThread();
		return Map.of(
				"thread", current.toString(),
				"virtual", current.isVirtual());
	}

}
