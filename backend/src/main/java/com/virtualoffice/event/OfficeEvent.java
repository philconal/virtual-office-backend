package com.virtualoffice.event;

import java.util.Map;

public record OfficeEvent(String eventId, String type, String agentId, String taskId, String ts, Map<String, Object> payload) { }
