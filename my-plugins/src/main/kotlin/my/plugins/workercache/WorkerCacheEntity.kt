package my.plugins.workercache

import org.gradle.caching.internal.CacheableEntity

class WorkerCacheEntity(
    private val identity: String,
    private val displayName: String,
    outputs: List<OutputTreeSpec>,
) : CacheableEntity {
    // TarBuildCacheEntryPacker expects output trees in deterministic order.
    private val sortedOutputs = outputs.sortedBy { it.name }

    override fun getIdentity(): String = identity
    override fun getType(): Class<*> = WorkerCacheEntity::class.java
    override fun getDisplayName(): String = displayName

    override fun visitOutputTrees(visitor: CacheableEntity.CacheableTreeVisitor) {
        for (spec in sortedOutputs) {
            visitor.visitOutputTree(spec.name, spec.type, spec.root)
        }
    }
}
