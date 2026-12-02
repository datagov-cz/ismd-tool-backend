package com.dia.ismdtoolbackend.repository;

/** A triple whose subject {@code referrer} names {@code target}; {@code graph} is null where the store has none. */
public record IriReference(String graph, String referrer, String target) {}
