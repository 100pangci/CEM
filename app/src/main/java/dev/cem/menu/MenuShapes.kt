package dev.cem.menu

import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** Signature-only checks; they never initialize or invoke a host class. */
internal object MenuShapes {
    fun isCreateDelegate(method: Method): Boolean {
        if (Modifier.isStatic(method.modifiers) || method.parameterCount != 0) return false
        val result = method.returnType
        if (result.isPrimitive || result == Void.TYPE) return false
        // The audited delegate is an abstract class. Requiring that rejects inherited accessors
        // such as ChromeActivity.getWebContents()/getActivityTab(), whose interfaces also expose
        // abstract zero-arg methods returning WindowAndroid (which owns an ArrayList field).
        if (result.isInterface || !Modifier.isAbstract(result.modifiers)) return false
        return result.methods.any { candidate ->
            Modifier.isAbstract(candidate.modifiers) &&
                !Modifier.isStatic(candidate.modifiers) &&
                candidate.parameterCount == 0 &&
                hasArrayListField(candidate.returnType)
        }
    }

    fun isMenuAction(method: Method): Boolean =
        !Modifier.isStatic(method.modifiers) &&
            method.parameterCount >= 2 &&
            method.parameterTypes[0] == Int::class.javaPrimitiveType &&
            method.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
            method.returnType == Boolean::class.javaPrimitiveType

    fun isBuildList(method: Method): Boolean =
        !Modifier.isStatic(method.modifiers) &&
            !Modifier.isAbstract(method.modifiers) &&
            method.parameterCount == 0 &&
            hasArrayListField(method.returnType)

    fun hasArrayListField(type: Class<*>): Boolean {
        var current: Class<*>? = type
        while (current != null && current != Any::class.java) {
            if (current.declaredFields.any { it.type == ArrayList::class.java }) return true
            current = current.superclass
        }
        return false
    }

    fun <T> unique(candidates: List<T>, shape: (T) -> Boolean, description: String): T? {
        val matches = candidates.filter(shape)
        return matches.singleOrNull() ?: run {
            if (matches.size > 1) throw MenuBindingMismatch("ambiguous $description")
            null
        }
    }
}

/** A pinned class or method no longer has the audited shape; the adapter must stay inert. */
internal class MenuBindingMismatch(message: String) : Exception(message)
