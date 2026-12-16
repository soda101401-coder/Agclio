package ai.antigem.data.git

object GitReviewIdentity {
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

    fun registeredDetached(porcelain: String, path: String): Boolean = detachedHead(porcelain, path) != null

    /** An exact HEAD from one unambiguous, non-prunable detached registration. */
    fun detachedHead(porcelain: String, path: String, requireUnlocked: Boolean = false): String? {
        if (!path.startsWith('/') || path.any { it.isISOControl() }) return null
        val record = porcelain.split("\u0000\u0000").asSequence()
            .map { it.split('\u0000') }
            .filter { it.firstOrNull() == "worktree $path" }
            .toList().singleOrNull() ?: return null
        if (record.count { it == "detached" } != 1 ||
            record.any { it.startsWith("branch ") || it == "bare" || it == "prunable" || it.startsWith("prunable ") }) {
            return null
        }
        if (requireUnlocked && record.any { it == "locked" || it.startsWith("locked ") }) return null
        return record.filter { it.startsWith("HEAD ") }.singleOrNull()
            ?.removePrefix("HEAD ")?.takeIf(::validOid)
    }
}
