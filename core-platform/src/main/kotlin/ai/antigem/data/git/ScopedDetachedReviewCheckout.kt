package ai.antigem.data.git

import ai.antigem.data.local.SharedProjectGitScope
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/**
 * A verified Git checkout, not an Agent permission, process sandbox or authority to start it.
 * Capture only from an exact path the person selected in Workbench; don't treat agent text as that selection.
 */
class ScopedDetachedReviewCheckout private constructor(
    private val scope: SharedProjectGitScope,
    val projectRoot: String,
    val path: String,
    val base: String,
    val selectedHead: String,
    private val projectIdentity: String,
    private val commonIdentity: String,
    private val checkoutIdentity: String,
    private val administrationIdentity: String,
    private val administrationPath: String,
) {
    fun isSameCheckout(other: ScopedDetachedReviewCheckout): Boolean =
        scope === other.scope && projectRoot == other.projectRoot && path == other.path &&
            projectIdentity == other.projectIdentity && commonIdentity == other.commonIdentity &&
            checkoutIdentity == other.checkoutIdentity && administrationIdentity == other.administrationIdentity &&
            administrationPath == other.administrationPath && base == other.base

    /** Pin the pristine selection before dispatch. A later caller must additionally attest provider ACL/identity. */
    suspend fun verifyFreshForWorker(expectedHead: String) {
        check(GitReviewIdentity.validOid(expectedHead) && selectedHead == expectedHead && selectedHead == base)
        validateSelection()
        val entries = scope.git(listOf("ls-files", "--stage", "-z"), path)
        check(entries.exitCode == 0 && entries.output.removeSuffix("\n").split('\u0000').none {
            it.startsWith("160000 ")
        })
        // Also refuse ignored files; a clean-looking checkout with ignored local agent/tool config is not fresh.
        val flags = scope.git(listOf("ls-files", "-v", "-z"), path)
        check(flags.exitCode == 0 && flags.output.removeSuffix("\n").split('\u0000').none {
            it.isNotEmpty() && (it.first() == 'S' || it.first().isLowerCase())
        })
        val status = scope.git(scope.filtersDisabled(path) + listOf(
            "-c", "core.fileMode=true", "-c", "core.ignoreStat=false",
            "status", "--porcelain=v1", "-z", "--untracked-files=all", "--ignored=matching", "--ignore-submodules=none",
        ), path)
        check(status.exitCode == 0 && status.output.isEmpty())
        validateSelection()
    }

    private suspend fun validateSelection() {
        val current = capture(scope, projectRoot, path, commonIdentity, requireUnlocked = true)
        check(isSameCheckout(current) && current.selectedHead == selectedHead)
        val admin = scope.hostPath(administrationPath).toPath()
        check(operationMarkers.none { !Files.notExists(admin.resolve(it), NOFOLLOW_LINKS) })
    }

    companion object {
        private val operationMarkers = listOf(
            "index.lock", "MERGE_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD", "rebase-apply", "rebase-merge", "sequencer",
        )

        suspend fun capture(
            scope: SharedProjectGitScope,
            projectRoot: String,
            selectedPath: String,
            expectedCommonIdentity: String? = null,
            requireUnlocked: Boolean = false,
        ): ScopedDetachedReviewCheckout {
            scope.verify()
            val base = checkNotNull(GitReviewIdentity.base(selectedPath))
            check(projectRoot.startsWith('/') && projectRoot != selectedPath &&
                projectRoot.none { it.isISOControl() } &&
                selectedPath.none { it.isISOControl() } &&
                selectedPath.substringBeforeLast('/') == projectRoot.substringBeforeLast('/'))
            val project = scope.identity(projectRoot)
            val checkout = scope.identity(selectedPath)
            check(project != checkout)
            val repo = scope.read(listOf("rev-parse", "--path-format=absolute", "--show-toplevel", "--git-common-dir"), projectRoot)
                .split('\n')
            check(repo.size == 2 && repo[0] == projectRoot)
            val common = scope.identity(repo[1])
            check(expectedCommonIdentity == null || expectedCommonIdentity == common)
            val head = checkNotNull(GitReviewIdentity.detachedHead(
                scope.read(listOf("worktree", "list", "--porcelain", "-z"), projectRoot), selectedPath, requireUnlocked,
            ))
            // Require Git's live resolution of the registered HEAD and base, not just its cached porcelain record.
            val target = scope.read(listOf("rev-parse", "--path-format=absolute", "--show-toplevel", "--git-common-dir",
                "--absolute-git-dir", "HEAD^{commit}", "$base^{commit}"), selectedPath).split('\n')
            check(target.size == 5 && target[0] == selectedPath && target[3] == head && target[4] == base &&
                scope.identity(target[1]) == common && target[2].startsWith("${repo[1]}/worktrees/"))
            val administration = scope.identity(target[2])
            check(administration != common)
            scope.verify()
            check(scope.identity(projectRoot) == project && scope.identity(repo[1]) == common &&
                scope.identity(selectedPath) == checkout)
            return ScopedDetachedReviewCheckout(
                scope, projectRoot, selectedPath, base, head, project, common, checkout, administration, target[2],
            )
        }
    }
}

/** Git status and diff can run configured filters, even with external diff helpers disabled. */
suspend fun SharedProjectGitScope.filtersDisabled(cwd: String): List<String> {
    val filters = git(listOf("config", "--name-only", "--get-regexp", "^filter\\..*\\.(process|clean|smudge|required)$"), cwd)
    check(filters.exitCode in 0..1)
    val driver = Regex("filter\\.([a-zA-Z0-9_.-]{1,80})\\.(?:process|clean|smudge|required)")
    val names = if (filters.exitCode == 1) emptyList() else filters.output.lineSequence()
        .filter { it.isNotBlank() }.map { checkNotNull(driver.matchEntire(it)).groupValues[1] }.distinct().toList()
    check(names.size <= 64)
    return names.flatMap { name -> listOf("-c", "filter.$name.process=", "-c", "filter.$name.clean=",
        "-c", "filter.$name.smudge=", "-c", "filter.$name.required=false") }
}

private suspend fun SharedProjectGitScope.read(args: List<String>, cwd: String): String {
    val result = git(listOf("--no-replace-objects") + args, cwd)
    check(result.exitCode == 0)
    return result.output.removeSuffix("\n")
}
