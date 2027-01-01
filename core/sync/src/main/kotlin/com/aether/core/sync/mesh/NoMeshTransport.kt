package com.aether.core.sync.mesh

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** No nearby phones: under maximum privacy the mesh, which Play services runs, is never started. */
object NoMeshTransport : MeshTransport {
    override val events: Flow<MeshEvent> = emptyFlow()

    override suspend fun start() = Unit

    override suspend fun stop() = Unit

    override suspend fun send(endpointId: String, bytes: ByteArray): Boolean = false
}
