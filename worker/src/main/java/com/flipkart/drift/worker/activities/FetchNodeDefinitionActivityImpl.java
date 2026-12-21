package com.flipkart.drift.worker.activities;

import lombok.extern.slf4j.Slf4j;
import com.flipkart.drift.persistence.cache.NodeDefinitionCache;
import com.flipkart.drift.commons.model.node.NodeDefinition;
import com.google.inject.Inject;

@Slf4j
public class FetchNodeDefinitionActivityImpl implements FetchNodeDefinitionAcitivity {
    private final NodeDefinitionCache nodeDefinitionCache;
    @Inject
    public FetchNodeDefinitionActivityImpl(NodeDefinitionCache nodeDefinitionCache) {
        this.nodeDefinitionCache = nodeDefinitionCache;
    }

    @Override
    public NodeDefinition fetchNodeDefinition(String nodeName,
                                              String version) {
        log.debug("Fetching node definition nodeName={} version={}", nodeName, version);
        // TODO : check where to get tenant from
        return nodeDefinitionCache.get(nodeName, version,
                                       "fk").get();
    }
}
