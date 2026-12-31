package com.aether.core.sync.di

import android.content.Context
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.privacy.MaximumPrivacy
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.DeviceDao
import com.aether.core.database.dao.UserDao
import com.aether.core.network.relay.DeviceCredentials
import com.aether.core.sync.engine.SyncEngine
import com.aether.core.sync.mesh.MeshBlobSink
import com.aether.core.sync.mesh.MeshMessenger
import com.aether.core.sync.mesh.MeshTransport
import com.aether.core.sync.mesh.NearbyMeshTransport
import com.aether.core.sync.mesh.NoMeshTransport
import com.aether.core.sync.outbox.OutboundEnvelopeSealer
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.Optional
import javax.inject.Singleton

/** Optional: the media layer binds a [MeshBlobSink]; without it voice notes over the mesh are dropped (text still works). */
@Module
@InstallIn(SingletonComponent::class)
abstract class MeshBlobSinkModule {
    @BindsOptionalOf
    abstract fun optionalBlobSink(): MeshBlobSink
}

/** Phase 077 — Nearby Connections local mesh. */
@Module
@InstallIn(SingletonComponent::class)
object MeshModule {
    @Provides
    @Singleton
    fun provideMeshTransport(@ApplicationContext context: Context): MeshTransport =
        if (MaximumPrivacy.on) NoMeshTransport else NearbyMeshTransport(context)

    @Provides
    @Singleton
    fun provideMeshMessenger(
        transport: MeshTransport,
        sealer: OutboundEnvelopeSealer,
        engine: SyncEngine,
        credentials: DeviceCredentials,
        blobs: Optional<MeshBlobSink>,
        ids: UlidGenerator,
        users: UserDao,
        devices: DeviceDao,
        clock: Clock,
    ): MeshMessenger = MeshMessenger(
        transport,
        sealer,
        engine,
        credentials,
        blobs.orElse(null),
        ids,
        allowed = { peer ->
            val id = peer.user.toString()
            val user = users.get(id)
            val device = devices.get(id, peer.device)
            user != null && user.identityVerified && !user.isBlocked && device != null &&
                device.revokedAt == null && device.identityKey != null
        },
        nowMillis = clock::nowMillis,
    )
}
