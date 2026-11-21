package dev.mixinmcp.resolve

import com.intellij.openapi.project.Project
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiType
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.TypeConversionUtil
import com.intellij.util.concurrency.annotations.RequiresReadLock

/**
 * Resolves methods within a class by name and optional parameter type list
 * or JVM method descriptor. Uses FqcnResolver and GlobalSearchScope.allScope
 * for dependency support.
 */
object MethodResolver {

    /** Result of [resolveDetailed]: either the resolved method or a diagnostic error. */
    sealed class Resolution {
        data class Found(val method: PsiMethod) : Resolution()
        data class Error(val message: String) : Resolution()
    }

    /**
     * Resolves a method by JVM descriptor. Tries the erased PSI descriptor, then type-name
     * matching (e.g. remapped names differ), then a bytecode-level match mapped back to PSI
     * when exactly one overload has that parameter count.
     */
    @RequiresReadLock
    fun resolveByDescriptor(
        project: Project,
        className: String,
        methodName: String,
        descriptor: String,
        scope: GlobalSearchScope = GlobalSearchScope.everythingScope(project),
    ): PsiMethod? {
        val psiClass: PsiClass = FqcnResolver.resolveNested(project, className, scope)
            ?: return null

        val methods: List<PsiMethod> = findMethodsByName(psiClass, methodName)
        if (methods.isEmpty()) return null
        methods.firstOrNull { matchesDescriptor(it, descriptor) }?.let { return it }

        val canonicalTypes: List<String> = DescriptorParser.parseParameterTypes(descriptor)
            ?: return null

        val parameterTypes: List<String> = DescriptorParser.toParameterTypesFormat(canonicalTypes)
        val psiMatched: List<PsiMethod> = methods.filter { matchesDescriptorTypes(it, canonicalTypes, parameterTypes) }
        if (psiMatched.isNotEmpty()) return psiMatched.first()

        val classBytes: ByteArray = ClassFileLocator.locate(project, className, scope)
            ?: return null
        val analysis: BytecodeAnalyzer.ClassAnalysis = BytecodeAnalyzer.analyze(classBytes, false)
        val bytecodeMatch: BytecodeAnalyzer.MethodInfo? = analysis.methods.find { m ->
            m.name == methodName && m.descriptor == descriptor
        }
        if (bytecodeMatch == null) return null

        return methods.singleOrNull { it.parameterList.parametersCount == canonicalTypes.size }
    }

    /**
     * Resolves a single method with full diagnostics. Returns [Resolution.Found] on
     * success, or [Resolution.Error] with an actionable message listing overloads,
     * suggesting parameterTypes or methodDescriptor, or noting that the class/method
     * doesn't exist.
     *
     * If both methodDescriptor and parameterTypes are provided, methodDescriptor
     * takes precedence. Error messages show both formats when applicable.
     */
    @RequiresReadLock
    fun resolveDetailed(
        project: Project,
        className: String,
        methodName: String,
        parameterTypes: List<String>? = null,
        methodDescriptor: String? = null,
        scope: GlobalSearchScope = GlobalSearchScope.everythingScope(project),
        pinnedModule: String? = null,
    ): Resolution {
        val psiClass: PsiClass = FqcnResolver.resolveNested(project, className, scope)
            ?: return Resolution.Error(FqcnResolver.notFoundInScopeMessage(project, className, pinnedModule))

        val methods: List<PsiMethod> = findMethodsByName(psiClass, methodName)

        if (methods.isEmpty()) {
            val syntheticHint: String = if ('$' in methodName) {
                " Names containing '\$' (lambda\$..., access\$..., bridges) are compiler-generated; " +
                    "such methods exist only in bytecode and are invisible to PSI-based tools. " +
                    "Use mixin_method_bytecode or mixin_class_bytecode, or query the enclosing source method."
            } else {
                ""
            }
            return Resolution.Error(
                "No method named '$methodName' found in ${psiClass.qualifiedName ?: className}.$syntheticHint",
            )
        }

        val effectiveTypes: List<String>? = when {
            !methodDescriptor.isNullOrBlank() -> {
                val canonical: List<String>? = DescriptorParser.parseParameterTypes(methodDescriptor)
                if (canonical == null) {
                    return Resolution.Error(
                        "Invalid method descriptor: '$methodDescriptor'. Expected format: (params)returnType, e.g. (Lnet/minecraft/world/entity/Entity;)V or ()V for no-arg methods",
                    )
                }
                DescriptorParser.toParameterTypesFormat(canonical)
            }
            parameterTypes != null -> parameterTypes
            else -> null
        }

        if (effectiveTypes != null) {
            val canonicalTypes: List<String>? = if (!methodDescriptor.isNullOrBlank()) {
                DescriptorParser.parseParameterTypes(methodDescriptor)
            } else null

            val matched: List<PsiMethod> = if (canonicalTypes != null) {
                methods.filter { matchesDescriptor(it, methodDescriptor.orEmpty()) }
                    .ifEmpty { methods.filter { matchesDescriptorTypes(it, canonicalTypes, effectiveTypes) } }
            } else {
                methods.filter { matchesParameterTypes(it, effectiveTypes) }
            }

            if (matched.isNotEmpty()) {
                return Resolution.Found(matched.first())
            }

            val byDescriptor: PsiMethod? = if (!methodDescriptor.isNullOrBlank()) {
                resolveByDescriptor(project, className, methodName, methodDescriptor, scope)
            } else null
            if (byDescriptor != null) {
                return Resolution.Found(byDescriptor)
            }

            return Resolution.Error(buildString {
                append("No overload of ${psiClass.qualifiedName}#$methodName matches ")
                if (!methodDescriptor.isNullOrBlank()) {
                    append("methodDescriptor '$methodDescriptor'")
                    append(" (parameterTypes equivalent: $effectiveTypes)")
                } else {
                    append("parameterTypes $effectiveTypes")
                }
                append(".\n Available overloads:\n")
                for (sig in formatOverloads(methods)) {
                    append("  $sig\n")
                }
            })
        }

        if (methods.size == 1) {
            return Resolution.Found(methods.first())
        }

        // methods.size > 1 isn't always an ambiguity: when a class overrides an
        // inherited method, findMethodsByName(name, true) returns both the override
        // and the inherited declaration as distinct PsiMethods sharing one canonical
        // parameter signature. Collapse by canonical types; if only one signature
        // remains, the agent's request is unambiguous and we pick the method declared
        // closest to the queried class (most-derived) so super-method walks and
        // call-hierarchy traversal start from the right anchor.
        val byCanonicalSig: Map<String, List<PsiMethod>> = methods.groupBy(::canonicalParamKey)
        if (byCanonicalSig.size == 1) {
            val mostDerived: PsiMethod = methods.firstOrNull {
                it.containingClass?.qualifiedName == psiClass.qualifiedName
            } ?: methods.first()
            return Resolution.Found(mostDerived)
        }

        return Resolution.Error(buildString {
            append("Multiple overloads of ${psiClass.qualifiedName}#$methodName.")
            append(" Pass parameterTypes or methodDescriptor to disambiguate:\n")
            for (sig in formatOverloads(methods)) {
                append("  $sig\n")
            }
        })
    }

    private fun canonicalParamKey(method: PsiMethod): String =
        method.parameterList.parameters.joinToString(",") { it.type.canonicalText }

    private fun findMethodsByName(psiClass: PsiClass, methodName: String): List<PsiMethod> {
        val methods: List<PsiMethod> = psiClass.findMethodsByName(methodName, true).toList()
        if (methods.isNotEmpty()) return methods
        return psiClass.methods.filter { it.name == methodName }
    }

    private fun matchesDescriptor(method: PsiMethod, descriptor: String): Boolean =
        PsiDescriptors.methodDescriptor(method).substringBefore(')') == descriptor.trim().substringBefore(')')

    private fun matchesParameterTypes(method: PsiMethod, parameterTypes: List<String>): Boolean {
        val params = method.parameterList.parameters
        return params.size == parameterTypes.size &&
            params.zip(parameterTypes).all { (param, expectedType) ->
                val erased: PsiType = TypeConversionUtil.erasure(param.type) ?: param.type
                param.type.presentableText == expectedType ||
                    param.type.canonicalText == expectedType ||
                    erased.presentableText == expectedType ||
                    erased.canonicalText == expectedType
            }
    }

    /**
     * Matches a PsiMethod's erased parameter types against descriptor-derived types. Tries
     * canonical and simple names since PSI may use either (remapped vs. fully-qualified).
     */
    private fun matchesDescriptorTypes(
        method: PsiMethod,
        canonicalTypes: List<String>,
        simpleTypes: List<String>,
    ): Boolean {
        val params = method.parameterList.parameters
        if (params.size != canonicalTypes.size) return false
        return params.zip(canonicalTypes.zip(simpleTypes)).all { (param, expected) ->
            val (canonical, simple) = expected
            val erased: PsiType = TypeConversionUtil.erasure(param.type) ?: param.type
            erased.canonicalText == canonical ||
                erased.presentableText == canonical ||
                erased.presentableText == simple
        }
    }

    private fun formatOverloads(methods: List<PsiMethod>): List<String> {
        val seen = mutableSetOf<String>()
        return methods.mapNotNull { method ->
            val params: String = method.parameterList.parameters
                .joinToString(", ") { "${it.type.presentableText} ${it.name}" }
            val typeList: String = method.parameterList.parameters
                .joinToString(", ") { "\"${it.type.presentableText}\"" }
            val sig = "${method.name}($params)"
            if (!seen.add(sig)) return@mapNotNull null
            val declClass = method.containingClass?.qualifiedName ?: "?"
            "$sig  →  parameterTypes: [$typeList]  (declared in $declClass)"
        }
    }
}
