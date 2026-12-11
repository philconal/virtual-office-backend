from agent_runtime.events import EventBus


def drain(q):
    out = []
    while not q.empty():
        out.append(q.get_nowait())
    return out


def test_new_subscriber_gets_snapshot_first():
    bus = EventBus(["assistant", "coding"])
    bus.publish("AGENT_STATUS_CHANGED", "coding", status="working")
    [snap] = drain(bus.subscribe())
    assert snap["type"] == "SNAPSHOT"
    assert snap["payload"]["agents"] == {"assistant": "idle", "coding": "working"}


def test_publish_reaches_every_subscriber_with_envelope():
    bus = EventBus(["coding"])
    a, b = bus.subscribe(), bus.subscribe()
    drain(a), drain(b)
    bus.publish("AGENT_MESSAGE", "coding", task_id="t1", text="done")
    for q in (a, b):
        [e] = drain(q)
        assert e["type"] == "AGENT_MESSAGE" and e["agentId"] == "coding" and e["taskId"] == "t1"
        assert e["payload"] == {"text": "done"} and e["eventId"] and e["ts"]


def test_unsubscribed_queue_gets_nothing():
    bus = EventBus(["coding"])
    q = bus.subscribe()
    drain(q)
    bus.unsubscribe(q)
    bus.publish("AGENT_MESSAGE", "coding", text="x")
    assert q.empty()


def test_status_tracks_latest_change():
    bus = EventBus(["coding"])
    bus.publish("AGENT_STATUS_CHANGED", "coding", status="working")
    assert bus.status["coding"] == "working"
    bus.publish("AGENT_STATUS_CHANGED", "coding", status="idle")
    assert bus.status["coding"] == "idle"
