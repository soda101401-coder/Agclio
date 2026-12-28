package com.agclio.data.git

import com.agclio.data.session.ScopedReadProjection
import com.agclio.data.session.ScopedReadState

/** Cached presentation identity, never a substitute for a native mutation receipt. */
data class GitProjectionOwner(val scope: String, val runtimeId: String, val path: String)

typealias GitReadProjection<K, V> = ScopedReadProjection<K, V>
typealias GitReadState<V> = ScopedReadState<V>
