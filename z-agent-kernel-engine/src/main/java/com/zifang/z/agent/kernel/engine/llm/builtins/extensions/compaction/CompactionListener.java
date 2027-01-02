package com.zifang.z.agent.kernel.engine.llm.builtins.extensions.compaction;

/**
 * Compaction listener — receives compaction events.
 */
public interface CompactionListener {

    void onCompaction(CompactionEvent event);
}
