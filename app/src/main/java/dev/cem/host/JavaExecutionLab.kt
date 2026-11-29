package dev.cem.host

import android.os.Handler
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy

/** Two fixed, harmless evaluations. Only compiled opt-in debug processes call this class. */
internal class JavaExecutionLab(
    private val abi: Chrome158Bindings,
    private val ui: Handler,
    token: String,
    private val report: (String, String) -> Unit,
) {
    enum class Route(val host: String, val path: String, val title: String?) {
        MAIN("127.0.0.1", "main", "CEM 0.5 Main"),
        NEXT("localhost", "next", "CEM 0.5 Next"),
        SAME("127.0.0.1", "same", null),
        CROSS("localhost", "cross", null),
    }

    private val urls = Route.entries.associateWith { "http://${it.host}:43766/cem-phase05/$token/${it.path}" }
    private val expected = mutableMapOf<Route, Any>()
    private val pending = mutableMapOf<Any, (String?) -> Unit>()
    private var evaluations = 0
    private var active = true

    fun title(value: Any?): Route? = Route.entries.firstOrNull { it.title != null && it.title == value }

    fun matches(frame: Any, route: Route): Boolean = active && abi.framePrivate.invoke(frame) == false &&
        expected.getOrPut(route) { abi.gurl.newInstance(urls.getValue(route)) } == abi.committed.invoke(frame)

    fun run(main: Any, route: Route, current: () -> Boolean) {
        val primaryId = abi.hostId(main)
        val frames = if (route == Route.MAIN) abi.descendants.invoke(main) as? List<*> else null
        for ((child, candidate) in listOf(Route.SAME to frames, Route.CROSS to frames)) {
            val frame = candidate?.take(32)?.filterNotNull()?.singleOrNull { it !== main && matches(it, child) } ?: continue
            val id = abi.hostId(frame)
            // Host relationship, not inferred from a cross-origin URL alone.
            report("java_frame", "fixture=${child.path};different_renderer=${id.childId != primaryId.childId}")
            executePair(frame, child, current)
        }
        executePair(main, route, current)
    }

    private fun executePair(frame: Any, route: Route, current: () -> Boolean) {
        val ref = WeakReference(frame)
        evaluate(frame, route, 1, current) first@{ result ->
            if (result != "\"cem-java-1\"") {
                report("java_eval", "fixture=${route.path};step=1;result=unexpected")
                return@first
            }
            report("java_eval", "fixture=${route.path};step=1;result=passed")
            val live = ref.get() ?: return@first
            evaluate(live, route, 2, current) { second ->
                report("java_eval", "fixture=${route.path};step=2;result=${if (second == "\"cem-java-2\"") "passed" else "unexpected"}")
            }
        }
    }

    private fun evaluate(frame: Any, route: Route, step: Int, current: () -> Boolean, result: (String?) -> Unit) {
        if (!active || evaluations >= 24 || pending.size >= 8 || !current() || !matches(frame, route)) return
        evaluations++
        val key = Any()
        val frameRef = WeakReference(frame)
        pending[key] = { value ->
            val live = frameRef.get()
            if (active && live != null && current() && matches(live, route)) result(value)
        }
        // Native code can keep the callback after tab/renderer destruction. It only retains
        // a weak lab reference and a request key, never the tab, frame, script or host adapter.
        val owner = WeakReference(this)
        val callbackMethod = abi.onResult
        val callback = Proxy.newProxyInstance(abi.callback.classLoader, arrayOf(abi.callback)) { self, method, args ->
            when (method) {
                callbackMethod -> {
                    owner.get()?.complete(key, (args?.singleOrNull() as? String)?.takeIf { it.length <= 32 })
                    null
                }
                else -> when (method.name) {
                    "equals" -> self === args?.singleOrNull()
                    "hashCode" -> System.identityHashCode(self)
                    "toString" -> "CemFixtureCallback"
                    else -> null
                }
            }
        }
        check(ui.postDelayed({
            if (pending.remove(key) != null) report("java_eval", "fixture=${route.path};step=$step;result=timeout")
        }, 5000L))
        abi.execute.invoke(frame, script(urls.getValue(route), step), callback)
    }

    private fun complete(key: Any, value: String?) {
        // No reflection or follow-up JS inside Chromium's native callback.
        ui.post {
            try {
                pending.remove(key)?.invoke(value)
            } catch (_: Exception) {
                close()
                report("java_eval", "result=callback_failed")
            } catch (_: LinkageError) {
                close()
                report("java_eval", "result=callback_failed")
            }
        }
    }

    fun close() {
        active = false
        pending.clear()
        expected.clear()
    }

    companion object {
        // Start at 1 for each global. After step 2 the page measures the shared DOM marker
        // and independently checks that the isolated global is still absent in MAIN world.
        private fun script(url: String, step: Int): String = """
            (() => {
              if (location.href !== '$url' || !document.documentElement ||
                  document.documentElement.getAttribute('data-cem-fixture') !== 'ready' ||
                  typeof globalThis.__cemMainSentinel !== 'undefined') return 'cem-rejected';
              const before = globalThis.__cemAndroidLabState;
              if (${if (step == 1) "before !== undefined" else "before !== 1"}) return 'cem-bad-state';
              globalThis.__cemAndroidLabState = $step;
              if ($step === 2) document.documentElement.setAttribute('data-cem-java-done', 'yes');
              return 'cem-java-$step';
            })()
        """.trimIndent()
    }
}
