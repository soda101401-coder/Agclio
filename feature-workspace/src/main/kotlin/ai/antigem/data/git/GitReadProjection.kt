package ai.antigem.data.git

import ai.antigem.data.session.ScopedReadProjection
import ai.antigem.data.session.ScopedReadState

/** Cached presentation identity, never a substitute for a native mutation receipt. */
data class GitProjectionOwner(val scope: String, val runtimeId: String, val path: String)

typealias GitReadProjection<K, V> = ScopedReadProjection<K, V>
typealias GitReadState<V> = ScopedReadState<V>
