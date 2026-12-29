package vn.hayi.shop.platform.realtime;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Server-Sent Events by channel (API 15 §4, Decision G9): a Branch's Backoffice stream or one Customer's stream. Events
 * are small signals; clients reload over REST. One instance (S6): events are fanned out in-process; the last
 * {@value #BUFFER} events of each channel are kept so a reconnect with {@code Last-Event-ID} gets what it missed.
 */
@Component
public class RealtimeHub {

	static final int BUFFER = 100;

	/** A stream's audience. */
	public record Channel(String kind, UUID id) {

		public static Channel branch(UUID branchId) {
			return new Channel("branch", branchId);
		}

		public static Channel customer(UUID customerId) {
			return new Channel("customer", customerId);
		}

		/** One Staff user's own signals, carried by each Branch stream that user opens (BE #226). */
		public static Channel staffUser(UUID userId) {
			return new Channel("staff-user", userId);
		}

	}

	/** An event as buffered: {@code seq} orders events across channels in publish order. */
	private record Buffered(long seq, Event event) {
	}

	/** @param id the outbox event id; resumes follow the publish order, not the id order */
	public record Event(String id, String name, Object data) {
	}

	private final Map<Channel, Set<SseEmitter>> emitters = new ConcurrentHashMap<>();

	private final Map<Channel, Deque<Buffered>> recent = new ConcurrentHashMap<>();

	private final AtomicLong sequence = new AtomicLong();

	/**
	 * Opens a stream; first replays the buffered events after {@code lastEventId}, if any.
	 * @param lastEventId the {@code Last-Event-ID} header, or {@code null}
	 */
	public SseEmitter subscribe(Channel channel, String lastEventId) {
		return subscribe(List.of(channel), lastEventId);
	}

	/**
	 * Opens one stream that carries the events of several channels (a Branch and the signed-in Staff user, BE #226);
	 * a resume replays what they missed in publish order.
	 */
	public SseEmitter subscribe(List<Channel> channels, String lastEventId) {
		SseEmitter emitter = new SseEmitter(0L);
		List<Set<SseEmitter>> sets = channels.stream()
			.map(channel -> this.emitters.computeIfAbsent(channel, key -> new CopyOnWriteArraySet<>()))
			.toList();
		Runnable leave = () -> sets.forEach(listeners -> listeners.remove(emitter));
		sets.forEach(listeners -> listeners.add(emitter));
		emitter.onCompletion(leave);
		emitter.onTimeout(leave);
		emitter.onError(ex -> leave.run());
		// A first line at once commits the response: the headers and these bytes reach the client (and any proxy) now,
		// not at the first event or heartbeat (BE #153: nothing arrived for 40 s and a proxy gave up).
		try {
			emitter.send(SseEmitter.event().comment("connected").reconnectTime(3000));
		}
		catch (IOException | IllegalStateException ex) {
			leave.run();
			return emitter;
		}
		if (lastEventId != null && !lastEventId.isBlank()) {
			// By position in publish order, not by id: a retried event can be published after newer ones (review of
			// PR #148). An id no longer buffered gets a "reset": the client reloads its list.
			List<Event> buffered = buffered(channels);
			int last = -1;
			for (int i = 0; i < buffered.size(); i++) {
				if (buffered.get(i).id().equals(lastEventId)) {
					last = i;
				}
			}
			List<Event> missed = (last >= 0) ? buffered.subList(last + 1, buffered.size())
					: List.of(new Event(lastEventId, "reset", java.util.Map.of()));
			for (Event event : missed) {
				if (!send(emitter, event)) {
					leave.run();
					break;
				}
			}
		}
		return emitter;
	}

	/**
	 * The HTTP answer of a stream: not cached, and not buffered by a proxy ({@code X-Accel-Buffering: no}), so every
	 * line reaches the client as it is sent (BE #153).
	 */
	public static ResponseEntity<SseEmitter> streaming(SseEmitter emitter) {
		return ResponseEntity.ok()
			.header("Cache-Control", "no-cache, no-transform")
			.header("X-Accel-Buffering", "no")
			.contentType(MediaType.TEXT_EVENT_STREAM)
			.body(emitter);
	}

	/** Sends to every open stream of the channel and keeps it for resumes. */
	public void publish(Channel channel, Event event) {
		Deque<Buffered> buffer = this.recent.computeIfAbsent(channel, key -> new ArrayDeque<>());
		synchronized (buffer) {
			buffer.addLast(new Buffered(this.sequence.incrementAndGet(), event));
			while (buffer.size() > BUFFER) {
				buffer.removeFirst();
			}
		}
		Set<SseEmitter> listeners = this.emitters.getOrDefault(channel, Set.of());
		for (SseEmitter emitter : listeners) {
			if (!send(emitter, event)) {
				listeners.remove(emitter);
			}
		}
	}

	/** A comment line every 25 s keeps proxies from closing idle streams (API 15 §4). */
	public void heartbeat() {
		// once per stream, also when it listens to several channels
		Set<SseEmitter> dead = new HashSet<>();
		openStreams().forEach(emitter -> {
			try {
				emitter.send(SseEmitter.event().comment("heartbeat"));
			}
			catch (IOException | IllegalStateException ex) {
				dead.add(emitter);
			}
		});
		this.emitters.values().forEach(listeners -> listeners.removeAll(dead));
	}

	private Set<SseEmitter> openStreams() {
		Set<SseEmitter> all = Collections.newSetFromMap(new IdentityHashMap<>());
		this.emitters.values().forEach(all::addAll);
		return all;
	}

	/**
	 * Completes every open stream (BE #156): called when the app stops, before the web server's graceful shutdown, so
	 * shutdown does not wait out its timeout for streams that never end. Clients reconnect with {@code Last-Event-ID}.
	 * @return how many streams were closed
	 */
	public int closeAll() {
		Set<SseEmitter> open = openStreams();
		this.emitters.values().forEach(listeners -> listeners.removeAll(open));
		for (SseEmitter emitter : open) {
			try {
				emitter.complete();
			}
			catch (IllegalStateException ex) {
				// already completed
			}
		}
		return open.size();
	}

	/** Open streams of a channel, for tests and metrics. */
	public int listeners(Channel channel) {
		return this.emitters.getOrDefault(channel, Set.of()).size();
	}

	private List<Event> buffered(List<Channel> channels) {
		List<Buffered> all = new ArrayList<>();
		for (Channel channel : channels) {
			Deque<Buffered> buffer = this.recent.getOrDefault(channel, new ArrayDeque<>());
			synchronized (buffer) {
				all.addAll(buffer);
			}
		}
		return all.stream().sorted(Comparator.comparingLong(Buffered::seq)).map(Buffered::event).toList();
	}

	private static boolean send(SseEmitter emitter, Event event) {
		try {
			emitter.send(SseEmitter.event().id(event.id()).name(event.name()).data(event.data(), MediaType.APPLICATION_JSON));
			return true;
		}
		catch (IOException | IllegalStateException ex) {
			return false;
		}
	}

}
