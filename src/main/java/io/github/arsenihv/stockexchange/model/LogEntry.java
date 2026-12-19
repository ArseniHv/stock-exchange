package io.github.arsenihv.stockexchange.model;

public record LogEntry(String type, String wallet_id, String stock_name) {}