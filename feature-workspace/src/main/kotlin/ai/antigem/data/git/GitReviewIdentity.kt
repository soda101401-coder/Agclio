package ai.antigem.data.git

internal object GitReviewIdentity {
    private val oid = Regex("(?:[0-9a-f]{40}|[0-9a-f]{64})")
    private val reviewName = Regex(".+-agclio-review-([0-9a-f]{40}|[0-9a-f]{64})-([0-9a-f]{12})")

    fun validOid(value: String): Boolean = oid.matches(value)

    fun sibling(root: String, base: String, nonce: String): String {
        require(validOid(base) && Regex("[0-9a-f]{12}").matches(nonce))
        val parent = root.substringBeforeLast('/')
        val name = root.substringAfterLast('/').take(60)
        require(parent.startsWith('/') && name.isNotBlank())
        return "$parent/$name-agclio-review-$base-$nonce"
    }

    fun base(path: String): String? = reviewName.matchEntire(path.substringAfterLast('/'))?.groupValues?.get(1)

    fun registeredDetached(porcelain: String, path: String): Boolean {
        val entries = porcelain.split('\u0000')
        var currentPath: String? = null
        var detached = false
        for (entry in entries) {
            when {
                entry.startsWith("worktree ") -> {
                    if (currentPath == path && detached) return true
                    currentPath = entry.removePrefix("worktree ")
                    detached = false
                }
                entry == "detached" -> detached = true
            }
        }
        return currentPath == path && detached
    }
}
