package com.github.blarc.ai.commits.intellij.plugin

import com.github.blarc.ai.commits.intellij.plugin.AICommitsUtils.isPathExcluded
import com.intellij.openapi.diff.impl.patch.IdeaTextPatchBuilder
import com.intellij.openapi.diff.impl.patch.UnifiedDiffWriter
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.vcsUtil.VcsUtil
import git4idea.GitCommit
import git4idea.GitVcs
import git4idea.history.GitHistoryUtils
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.idea.svn.SvnUtil
import org.jetbrains.idea.svn.SvnVcs
import java.io.StringWriter
import com.github.blarc.ai.commits.intellij.plugin.settings.ProjectSettings
import com.intellij.openapi.components.service
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vcs.changes.BinaryContentRevision
import git4idea.commands.Git
import git4idea.commands.GitCommand
import git4idea.commands.GitLineHandler

object AICommitsVcsUtils {

    private const val GIT_CHECK_IGNORE_CHUNK_SIZE = 200
    private const val MAX_LISTED_FILES = 200

    suspend fun getCommonBranch(changes: List<Change>, project: Project): String? {
        return withContext(Dispatchers.IO) {
            changes.mapNotNull {
                it.virtualFile?.let { virtualFile ->
                    VcsUtil.getVcsFor(project, virtualFile)?.let { vcs ->
                        when {
                            isSvnAvailable() && vcs is SvnVcs -> {
                                SvnUtil.getUrl(vcs, VfsUtilCore.virtualToIoFile(virtualFile))?.let { url ->
                                    extractSvnBranchName(url.toDecodedString())
                                }
                            }

                            vcs is GitVcs -> {
                                GitRepositoryManager.getInstance(project)
                                    .getRepositoryForFile(it.virtualFile)
                                    ?.currentBranchName
                            }

                            else -> {
                                null
                            }
                        }
                    }
                }
            }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
        }
    }

    fun computeDiff(
        includedChanges: List<Change>,
        reversePatch: Boolean,
        project: Project
    ): String {
        val settings = project.service<ProjectSettings>()

        // go through included changes, create a map of the repository to changes and discard nulls
        val changesByRepository = includedChanges
            .filter {
                it.filePath()?.path?.let { path ->
                    !isPathExcluded(path, project)
                } ?: false
            }
            .mapNotNull { change ->
                change.filePath()?.let { filePath ->
                    VcsUtil.getVcsRootFor(project, filePath)?.let { vcsRoot ->
                        vcsRoot to change
                    }
                }
            }
            .filter { !it.second.isSubmoduleChange(project) }
            .groupBy({ it.first }, { it.second })
            .mapValues { (vcsRoot, changes) ->
                if (settings.excludeGitIgnoredFiles) removeGitIgnored(project, vcsRoot, changes) else changes
            }
            .filterValues { it.isNotEmpty() }

        val changedFiles = mutableListOf<String>()

        // compute diff for each repository
        val diff = changesByRepository
            .map { (vcsRoot, changes) ->
                changes.forEach { changedFiles += "${changeTypeLetter(it)} ${relativePath(vcsRoot, it)}" }

                val (summarizedChanges, patchedChanges) = if (settings.summarizeBinaryAndDeletedFiles) {
                    changes.partition { it.type == Change.Type.DELETED || it.isBinary() }
                } else {
                    emptyList<Change>() to changes
                }

                val stringWriter = StringWriter()
                stringWriter.write("Repository: ${vcsRoot.path}\n")
                summarizedChanges.forEach { stringWriter.write(summaryLine(vcsRoot, it) + "\n") }

                if (patchedChanges.isNotEmpty()) {
                    val filePatches = IdeaTextPatchBuilder.buildPatch(
                        project,
                        patchedChanges,
                        vcsRoot.toNioPath(), reversePatch, true
                    )
                    UnifiedDiffWriter.write(project, filePatches, stringWriter, "\n", null)
                }
                stringWriter.toString()
            }
            .joinToString("\n")

        return limitDiffSize(diff, changedFiles, settings.maxDiffSize)
    }

    private fun removeGitIgnored(project: Project, vcsRoot: VirtualFile, changes: List<Change>): List<Change> {
        if (GitRepositoryManager.getInstance(project).getRepositoryForRootQuick(vcsRoot) == null) {
            return changes
        }

        val ignoredPaths = mutableSetOf<String>()
        changes.mapNotNull { it.filePath() }.distinct().chunked(GIT_CHECK_IGNORE_CHUNK_SIZE).forEach { filePaths ->
            val handler = GitLineHandler(project, vcsRoot, GitCommand.CHECK_IGNORE).apply {
                setSilent(true)
                addParameters("--no-index")
                endOptions()
                addRelativePaths(filePaths)
            }
            val result = Git.getInstance().runCommand(handler)
            if (!result.success(0, 1)) {
                return changes
            }
            ignoredPaths += result.output.map { it.trim() }.filter { it.isNotEmpty() }
        }

        if (ignoredPaths.isEmpty()) return changes
        return changes.filterNot { relativePath(vcsRoot, it) in ignoredPaths }
    }

    private fun Change.isBinary(): Boolean {
        return beforeRevision is BinaryContentRevision ||
                afterRevision is BinaryContentRevision ||
                filePath()?.fileType?.isBinary == true
    }

    private fun relativePath(vcsRoot: VirtualFile, change: Change): String {
        val path = change.filePath()?.path ?: return ""
        return FileUtil.getRelativePath(vcsRoot.path, path, '/') ?: path
    }

    private fun changeTypeLetter(change: Change): String = when (change.type) {
        Change.Type.NEW -> "A"
        Change.Type.DELETED -> "D"
        Change.Type.MOVED -> "R"
        else -> "M"
    }

    private fun summaryLine(vcsRoot: VirtualFile, change: Change): String {
        val path = relativePath(vcsRoot, change)
        return when {
            change.type == Change.Type.DELETED -> "Deleted file: $path"
            change.type == Change.Type.NEW -> "Binary file added: $path"
            else -> "Binary file changed: $path"
        }
    }

    private fun limitDiffSize(diff: String, changedFiles: List<String>, maxSize: Int): String {
        if (maxSize <= 0 || diff.length <= maxSize) return diff

        val cutIndex = diff.lastIndexOf('\n', maxSize).takeIf { it > 0 } ?: maxSize
        return buildString {
            append("Note: the diff is too large and was truncated to ${cutIndex} of ${diff.length} characters.\n")
            append("All changed files:\n")
            changedFiles.take(MAX_LISTED_FILES).forEach { append("  ").append(it).append('\n') }
            if (changedFiles.size > MAX_LISTED_FILES) {
                append("  ... and ${changedFiles.size - MAX_LISTED_FILES} more\n")
            }
            append('\n')
            append(diff, 0, cutIndex)
            append("\n[... diff truncated ...]\n")
        }
    }

    suspend fun getLastCommitChanges(project: Project): List<Change> =
        withContext(Dispatchers.IO) {
            GitRepositoryManager.getInstance(project).repositories.map { repo ->
                GitHistoryUtils.history(project, repo.root, "--max-count=1")
            }.filter { commits ->
                commits.isNotEmpty()
            }.flatMap { commits ->
                (commits.first() as GitCommit).changes
            }
        }

    suspend fun getPreviousCommitMessages(n: Int, includedChanges: List<Change>, project: Project): List<String> =
        withContext(Dispatchers.IO) {
            if (n <= 0) return@withContext emptyList()
            val repositories = affectedGitRepositories(includedChanges, project)
            if (repositories.isEmpty()) return@withContext emptyList()

            repositories
                .asSequence()
                .flatMap { repo ->
                    GitHistoryUtils.history(project, repo.root, "--max-count=$n").asSequence()
                }
                .sortedByDescending { it.commitTime }
                .take(n)
                .map { it.fullMessage }
                .toList()
        }


    suspend fun affectedGitRepositories(includedChanges: List<Change>, project: Project): Set<GitRepository> =
        withContext(Dispatchers.IO) {
            val repoManager = GitRepositoryManager.getInstance(project)
            val vcsManager = ProjectLevelVcsManager.getInstance(project)

            includedChanges.asSequence()
                .mapNotNull { changeVirtualFile(it) }
                .mapNotNull { file -> vcsManager.getVcsRootObjectFor(file)?.path }
                .mapNotNull { root -> repoManager.getRepositoryForRoot(root) }
                .toSet()
        }

    private fun changeVirtualFile(change: Change): VirtualFile? =
        change.virtualFile ?: change.afterRevision?.file?.virtualFile ?: change.beforeRevision?.file?.virtualFile

    private fun extractSvnBranchName(url: String): String? {
        val normalizedUrl = url.lowercase()

        // Standard SVN layout: repository/trunk, repository/branches/name, repository/tags/name
        return when {
            normalizedUrl.contains("/branches/") -> {
                val branchPart = url.substringAfter("/branches/")
                val endIndex = branchPart.indexOf('/')
                if (endIndex > 0) branchPart.substring(0, endIndex) else branchPart
            }

            normalizedUrl.contains("/tags/") -> {
                val tagPart = url.substringAfter("/tags/")
                val endIndex = tagPart.indexOf('/')
                if (endIndex > 0) "tag: ${tagPart.substring(0, endIndex)}" else "tag: $tagPart"
            }

            normalizedUrl.contains("/trunk") -> "trunk"
            else -> null // fallback: no branch concept available
        }
    }

    private fun isClassAvailable(className: String): Boolean {
        return try {
            Class.forName(className)
            true
        } catch (e: ClassNotFoundException) {
            false
        }
    }

    private fun isSvnAvailable(): Boolean {
        return isClassAvailable("org.jetbrains.idea.svn.SvnVcs") && isClassAvailable("org.jetbrains.idea.svn.SvnUtil")
    }
}
