package com.easy.bpm.extensions.sdk

import java.util.Collections
import java.util.ServiceLoader

/** Messages contain fixed platform codes only; provider exceptions and descriptor contents are never attached. */
class ExtensionPackageException(reason: String) : IllegalArgumentException("Extension package rejected") {
    val code = reason.takeIf { it in setOf("PACKAGE_LIMIT", "PACKAGE_DISCOVERY_FAILED", "UNSUPPORTED_RUNTIME_API", "INVALID_DESCRIPTOR", "DUPLICATE_PACKAGE", "EXECUTOR_MISMATCH", "INVALID_PACKAGE") } ?: "INVALID_PACKAGE"
}

object ExtensionPackages {
    /** Operator-approved providers on the runtime classpath only. No downloading, reflection strings or hot installation. */
    @JvmStatic @JvmOverloads
    fun discover(classLoader: ClassLoader = Thread.currentThread().contextClassLoader ?: ExtensionPackages::class.java.classLoader): List<ExtensionPackage> {
        try {
            val packages = ArrayList<ExtensionPackage>()
            val iterator = ServiceLoader.load(ExtensionPackageProvider::class.java, classLoader).iterator()
            var providers = 0
            while (iterator.hasNext()) {
                if (++providers > 100) throw ExtensionPackageException("PACKAGE_LIMIT")
                val supplied = iterator.next().packages()
                if (supplied.size > 100 || supplied.size + packages.size > 100) throw ExtensionPackageException("PACKAGE_LIMIT")
                packages.addAll(supplied)
            }
            return validate(packages)
        } catch (error: Throwable) {
            if (error is VirtualMachineError || error is ThreadDeath) throw error
            if (error is ExtensionPackageException) throw error
            throw ExtensionPackageException("PACKAGE_DISCOVERY_FAILED")
        }
    }

    /** Validates package executor coverage and returns immutable descriptor/map/list snapshots. */
    @JvmStatic fun validate(packages: List<ExtensionPackage>): List<ExtensionPackage> {
        try {
            if (packages.size > 100) throw ExtensionPackageException("PACKAGE_LIMIT")
            val identities = HashSet<Pair<String, String>>()
            val result = ArrayList<ExtensionPackage>()
            for (item in packages) {
                if (item.runtimeApiVersion != 1) throw ExtensionPackageException("UNSUPPORTED_RUNTIME_API")
                if (ExtensionValidator.validate(item.descriptor).isNotEmpty()) throw ExtensionPackageException("INVALID_DESCRIPTOR")
                if (!identities.add(item.descriptor.id to item.descriptor.version)) throw ExtensionPackageException("DUPLICATE_PACKAGE")
                if ((item.executors as Map<*, *>).any { it.key !is String || it.value !is ActionExecutor }) throw ExtensionPackageException("EXECUTOR_MISMATCH")
                val expected = if (item.descriptor.schemaVersion == 2) item.descriptor.actions.map { it.id }.toSet() else emptySet()
                if (item.executors.keys != expected) throw ExtensionPackageException("EXECUTOR_MISMATCH")
                result.add(item.copy(descriptor = snapshot(item.descriptor), executors = Collections.unmodifiableMap(LinkedHashMap(item.executors))))
            }
            return Collections.unmodifiableList(result)
        } catch (error: Throwable) {
            if (error is VirtualMachineError || error is ThreadDeath) throw error
            if (error is ExtensionPackageException) throw error
            throw ExtensionPackageException("INVALID_PACKAGE")
        }
    }

    private fun snapshot(value: ExtensionDescriptor): ExtensionDescriptor = value.copy(actions = frozen(value.actions.map { action ->
        action.copy(configuration = frozen(action.configuration), inputs = frozen(action.inputs), outputs = frozen(action.outputs))
    }))
    private fun <T> frozen(values: List<T>): List<T> = Collections.unmodifiableList(ArrayList(values))
}
