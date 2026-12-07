package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.controller.dto.ResolvedConceptDto;
import com.dia.ismdtoolbackend.enums.SearchSource;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.cache.transaction.TransactionAwareCacheManagerProxy;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** After an ISMD write reaches Fuseki, what was resolved from ISMD goes; NKD-only resolutions stay. */
class ReferencedConceptResolutionEngineEvictionTest {

    private static ResolvedConceptDto dto(String iri, SearchSource source, ResolvedConceptDto range) {
        return new ResolvedConceptDto(iri, Map.of("cs", iri), null, null, null, source, null, range);
    }

    @Test
    void dropsIsmdEntriesAndEntriesEmbeddingAnIsmdTarget_keepsNkdOnes() {
        CaffeineCacheManager caffeine = new CaffeineCacheManager();
        CacheManager manager = new TransactionAwareCacheManagerProxy(caffeine);   // as CacheConfig wraps it
        caffeine.setCacheNames(java.util.List.of(ReferencedConceptResolutionEngine.CACHE_NAME));
        Cache cache = manager.getCache(ReferencedConceptResolutionEngine.CACHE_NAME);
        cache.put("ismd", dto("ismd", SearchSource.ISMD, null));
        cache.put("display::ismd", dto("ismd", SearchSource.ISMD, null));
        cache.put("nkd", dto("nkd", SearchSource.NKD, null));
        cache.put("nkd-vztah", dto("nkd-vztah", SearchSource.NKD, dto("ismd", SearchSource.ISMD, null)));
        cache.put("nkd-only::nkd", dto("nkd", SearchSource.NKD, dto("nkd", SearchSource.NKD, null)));

        new ReferencedConceptResolutionEngine(null, null, null, manager).outboxApplied();

        assertThat(cache.get("ismd")).isNull();
        assertThat(cache.get("display::ismd")).isNull();
        assertThat(cache.get("nkd-vztah")).isNull();
        assertThat(cache.get("nkd")).isNotNull();
        assertThat(cache.get("nkd-only::nkd")).isNotNull();
    }
}
