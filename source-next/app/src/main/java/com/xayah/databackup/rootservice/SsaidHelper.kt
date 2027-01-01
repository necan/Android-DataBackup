package com.xayah.databackup.rootservice

import com.xayah.databackup.entity.restore.PendingSsaidChange
import com.xayah.databackup.util.LogHelper
import com.xayah.databackup.util.PathHelper
import java.io.File
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.xml.sax.InputSource

internal object SsaidHelper {
    private const val TAG = "SsaidHelper"
    private const val STAGING_DIR = "/data/local/tmp/databackup-ssaid"
    private const val BACKUP_DIR = "/data/local/tmp/databackup-ssaid-bak"
    private val HEX_SSAID_REGEX = Regex("^[0-9a-fA-F]{16}$")

    fun isValidSsaid(value: String?): Boolean = value != null && HEX_SSAID_REGEX.matches(value)

    fun readSsaid(userId: Int, packageName: String, uid: Int): String? {
        val file = File(PathHelper.getSsaidFilePath(userId = userId))
        if (file.isFile.not() || file.canRead().not()) {
            return null
        }
        return runCatching {
            val content = file.readText(Charsets.UTF_8)
            parseSsaidFromXml(xml = content, packageName = packageName, uid = uid)
        }.onFailure { error ->
            LogHelper.w(TAG, "readSsaid", "Failed to read SSAID for user=$userId, pkg=$packageName: ${error.javaClass.simpleName}")
        }.getOrNull()
    }

    fun parseSsaidFromXml(xml: String, packageName: String, uid: Int): String? {
        val doc = parseXmlDocument(xml = xml)
        val nodes = doc.getElementsByTagName("setting")
        val uidStr = uid.toString()
        var fallbackMatch: String? = null
        for (i in 0 until nodes.length) {
            val elem = nodes.item(i) as? Element ?: continue
            if (elem.getAttribute("package") != packageName) {
                continue
            }
            val value = elem.getAttribute("value").takeIf { isValidSsaid(it) } ?: continue
            if (elem.getAttribute("name") == uidStr) {
                return value
            }
            if (fallbackMatch == null) {
                fallbackMatch = value
            }
        }
        return fallbackMatch
    }

    fun prepareUpdatedSsaidXml(originalXml: String, updates: List<PendingSsaidChange>): String {
        require(updates.isNotEmpty()) { "SSAID updates cannot be empty" }
        updates.forEach { change ->
            require(change.packageName.isNotBlank()) { "Invalid package name in SSAID update" }
            require(change.uid > 0) { "Invalid uid in SSAID update" }
            require(isValidSsaid(change.ssaid)) { "Invalid SSAID format: ${change.ssaid}" }
        }

        val doc = parseXmlDocument(xml = originalXml)
        val nodes = doc.getElementsByTagName("setting")
        var maxId = 0
        for (i in 0 until nodes.length) {
            val elem = nodes.item(i) as? Element ?: continue
            val parsedId = elem.getAttribute("id").toIntOrNull()
            if (parsedId != null && parsedId > maxId) {
                maxId = parsedId
            }
        }

        val lineSeparator = if (originalXml.contains("\r\n")) "\r\n" else "\n"
        val normalizedLines = originalXml.replace("\r\n", "\n").split("\n").toMutableList()
        val trailingEmpty = normalizedLines.isNotEmpty() && normalizedLines.last().isEmpty()
        if (trailingEmpty) {
            normalizedLines.removeAt(normalizedLines.lastIndex)
        }

        val matchedPackages = mutableSetOf<String>()
        val updatesByPackage = updates.associateBy { it.packageName }

        for (index in normalizedLines.indices) {
            val line = normalizedLines[index]
            if (line.contains("<setting ").not()) {
                continue
            }
            val matchedPkg = updatesByPackage.keys.firstOrNull { pkg ->
                line.contains("""package="$pkg"""")
            } ?: continue
            val change = updatesByPackage.getValue(matchedPkg)
            var updatedLine = replaceXmlAttr(line = line, attr = "name", newValue = change.uid.toString())
            updatedLine = replaceXmlAttr(line = updatedLine, attr = "value", newValue = change.ssaid)
            updatedLine = replaceXmlAttr(line = updatedLine, attr = "defaultValue", newValue = change.ssaid)
            normalizedLines[index] = updatedLine
            matchedPackages.add(matchedPkg)
        }

        val missingUpdates = updates.filter { it.packageName !in matchedPackages }
        if (missingUpdates.isNotEmpty()) {
            val closingIndex = normalizedLines.indexOfLast { it.trim() == "</settings>" }
            check(closingIndex >= 0) { "Invalid settings_ssaid.xml: missing </settings> closing tag" }
            val newLines = missingUpdates.map { change ->
                maxId += 1
                """  <setting id="$maxId" name="${change.uid}" value="${change.ssaid}" package="${change.packageName}" defaultValue="${change.ssaid}" defaultSysSet="false" tag="null" />"""
            }
            normalizedLines.addAll(closingIndex, newLines)
        }

        val result = buildString {
            append(normalizedLines.joinToString(lineSeparator))
            if (trailingEmpty) {
                append(lineSeparator)
            }
        }

        // Round-trip parse verification before allowing disk write
        val verifiedDoc = parseXmlDocument(xml = result)
        val verifiedNodes = verifiedDoc.getElementsByTagName("setting")
        val verifiedMap = mutableMapOf<String, Triple<String, String, String>>()
        for (i in 0 until verifiedNodes.length) {
            val elem = verifiedNodes.item(i) as? Element ?: continue
            verifiedMap[elem.getAttribute("package")] = Triple(
                elem.getAttribute("name"),
                elem.getAttribute("value"),
                elem.getAttribute("defaultValue"),
            )
        }
        updates.forEach { change ->
            val actual = checkNotNull(verifiedMap[change.packageName]) {
                "Verification failed: missing entry for ${change.packageName}"
            }
            check(actual.first == change.uid.toString() && actual.second == change.ssaid && actual.third == change.ssaid) {
                "Verification failed: mismatched SSAID entry for ${change.packageName}"
            }
        }
        return result
    }

    fun commitPendingSsaidsAndSoftReboot(changes: List<PendingSsaidChange>): Boolean {
        if (changes.isEmpty()) {
            return true
        }
        return runCatching {
            val stagingDir = File(STAGING_DIR)
            val backupDir = File(BACKUP_DIR)
            check(stagingDir.mkdirs() || stagingDir.isDirectory) { "Failed to create SSAID staging directory" }
            check(backupDir.mkdirs() || backupDir.isDirectory) { "Failed to create SSAID backup directory" }

            val timestamp = System.currentTimeMillis()
            val groupedByUser = changes.groupBy { it.userId }
            val preparedUsers = mutableListOf<Int>()

            for ((userId, userChanges) in groupedByUser) {
                val targetFile = File(PathHelper.getSsaidFilePath(userId = userId))
                check(targetFile.isFile) { "Target settings_ssaid.xml does not exist for user $userId" }
                val originalXml = targetFile.readText(Charsets.UTF_8)
                val backupFile = File(backupDir, "settings_ssaid_${userId}_${timestamp}.xml")
                backupFile.writeText(originalXml, Charsets.UTF_8)

                val updatedXml = prepareUpdatedSsaidXml(originalXml = originalXml, updates = userChanges)
                val stagedFile = File(stagingDir, "settings_ssaid_${userId}.new")
                stagedFile.writeText(updatedXml, Charsets.UTF_8)
                preparedUsers.add(userId)
            }

            val scriptFile = File(stagingDir, "apply.sh")
            val scriptContent = buildApplyScript(userIds = preparedUsers)
            scriptFile.writeText(scriptContent, Charsets.UTF_8)
            scriptFile.setExecutable(true, false)

            // Detach completely from zygote/system_server process group so 'stop' will not kill apply.sh.
            val launchCmd = "if command -v setsid >/dev/null 2>&1; then " +
                "setsid /system/bin/sh ${scriptFile.path} </dev/null >$STAGING_DIR/apply.log 2>&1 & " +
                "else " +
                "nohup /system/bin/sh ${scriptFile.path} </dev/null >$STAGING_DIR/apply.log 2>&1 & " +
                "fi"
            ProcessBuilder("/system/bin/sh", "-c", launchCmd).start()
            LogHelper.i(TAG, "commitPendingSsaidsAndSoftReboot", "Dispatched offline SSAID commit for users=$preparedUsers")
            true
        }.onFailure { error ->
            LogHelper.e(TAG, "commitPendingSsaidsAndSoftReboot", "Failed to commit pending SSAIDs", error)
        }.getOrDefault(false)
    }

    internal fun buildApplyScript(userIds: List<Int>): String = buildString {
        appendLine("#!/system/bin/sh")
        appendLine("trap '' HUP TERM INT")
        appendLine("sleep 1")
        appendLine("stop")
        appendLine("i=0")
        appendLine("while pidof system_server >/dev/null 2>&1; do")
        appendLine("  sleep 1")
        appendLine("  i=\$((i+1))")
        appendLine("  if [ \"\$i\" -ge 15 ]; then")
        appendLine("    echo \"Timeout waiting for system_server exit\" >&2")
        appendLine("    start")
        appendLine("    exit 1")
        appendLine("  fi")
        appendLine("done")
        for (userId in userIds) {
            val targetPath = PathHelper.getSsaidFilePath(userId = userId)
            val stagedPath = "$STAGING_DIR/settings_ssaid_${userId}.new"
            appendLine("if [ -f \"$stagedPath\" ]; then")
            appendLine("  cp -f \"$stagedPath\" \"$targetPath\"")
            appendLine("  chown system:system \"$targetPath\"")
            appendLine("  chmod 600 \"$targetPath\"")
            appendLine("  chcon u:object_r:system_data_file:s0 \"$targetPath\"")
            appendLine("  rm -f \"$stagedPath\"")
            appendLine("fi")
        }
        appendLine("sync")
        appendLine("start")
    }

    private fun replaceXmlAttr(line: String, attr: String, newValue: String): String {
        val pattern = Regex("""\b$attr="[^"]*"""")
        return if (pattern.containsMatchIn(line)) {
            pattern.replaceFirst(line, """$attr="$newValue"""")
        } else {
            line
        }
    }

    private fun parseXmlDocument(xml: String): org.w3c.dom.Document {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        val builder = factory.newDocumentBuilder()
        return builder.parse(InputSource(StringReader(xml)))
    }
}
