package io.github.arsenihv.stockexchange.dto;


import java.util.List;

import io.github.arsenihv.stockexchange.model.StockEntry;

public record StocksRequest(List<StockEntry> stocks) {}