package com.rental.ai.dto;

public record Chunk(String id, String content, int chunkIndex, String title, String source, double score) {}
