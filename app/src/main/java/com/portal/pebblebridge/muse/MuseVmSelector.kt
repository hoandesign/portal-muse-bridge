package com.portal.pebblebridge.muse

/**
 * VM selection and `preferred_vm_id` validation matching upstream `muse_api.vm_session_id()`,
 * `service.select_vm()`, and `protocols/test-vectors/vm-select-v1.json` (PRs #644, #674).
 */
object MuseVmSelector {
  private const val MAX_PREFERRED_VM_ID_LEN = 64
  private const val MAX_DNS_LABEL_LEN = 63
  private val SCHEME_PREFIX_REGEX = Regex("""^[A-Za-z][A-Za-z0-9+.-]*://(.*)$""")
  private val HOST_LABEL_REGEX = Regex("""^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$""")

  /** True when [value] is 1..64 printable non-whitespace ASCII bytes (`0x21..0x7E`). */
  fun isValidPreferredVmId(value: String): Boolean {
    if (value.isEmpty() || value.length > MAX_PREFERRED_VM_ID_LEN) return false
    return value.all { it.code in 0x21..0x7E }
  }

  /**
   * Derives the VM session ID:
   * - Non-blank [vmId] always wins over [vmWsUrl].
   * - Otherwise parses [vmWsUrl]'s host, requires a dot (rejecting bare hosts like `localhost`),
   *   and returns the first DNS label if it is a valid RFC hostname label.
   */
  fun vmSessionId(vmId: String, vmWsUrl: String): String? {
    val trimmedId = vmId.trim()
    if (trimmedId.isNotEmpty()) return trimmedId
    val m = SCHEME_PREFIX_REGEX.matchEntire(vmWsUrl.trim()) ?: return null
    val rest = m.groupValues[1]
    val authEnd = rest.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) rest.length else it }
    val authority = rest.substring(0, authEnd)
    if (authority.isEmpty() || authority.contains('@') || authority.contains('\\') || authority.startsWith("[")) {
      return null
    }
    val host = authority.substringBefore(':')
    if (!host.contains('.')) return null
    val label = host.substringBefore('.')
    if (label.isEmpty() || label.length > MAX_DNS_LABEL_LEN) return null
    return if (HOST_LABEL_REGEX.matches(label)) label else null
  }

  /**
   * Selects a VM from [vms] without ever matching by display name:
   * 1. [preferredVmId] matching resolved [vmSessionId]
   * 2. First entry marked `isDefault`
   * 3. First entry in [vms]
   *
   * Returns a [VmInfo] whose `vmId` is normalized to the resolved session ID, or `null` if the
   * chosen VM has no valid session ID (matching `vm-select-v1.json`).
   */
  fun selectVm(vms: List<VmInfo>, preferredVmId: String): VmInfo? {
    if (vms.isEmpty()) return null
    val preferred = preferredVmId.trim()
    val candidates = vms.map { vm -> vm to vmSessionId(vm.vmId, vm.vmWsUrl) }
    val chosen = (if (preferred.isNotEmpty()) candidates.firstOrNull { it.second == preferred } else null)
      ?: candidates.firstOrNull { it.first.isDefault }
      ?: candidates.first()
    val sessionId = chosen.second ?: return null
    return chosen.first.copy(vmId = sessionId)
  }
}
