package dev.cem.host.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnchorResolverTest {
    private fun hostGraph(): FakeClassGraph {
        val graph = FakeClassGraph()
        // TabImpl : Tab
        graph.addClass(AnchorResolver.TAB, ClassGraph.ACC_PUBLIC or ClassGraph.ACC_INTERFACE or ClassGraph.ACC_ABSTRACT)
        graph.addMethod(AnchorResolver.TAB, "isIncognito", emptyList(), "Z")
        graph.addMethod(AnchorResolver.TAB, "getUrl", emptyList(), ClassGraph.descriptor(AnchorResolver.GURL))
        graph.addClass(AnchorResolver.TAB_IMPL, interfaces = listOf(AnchorResolver.TAB))
        graph.addMethod(AnchorResolver.TAB_IMPL, "show", listOf("I"), "V")
        graph.addMethod(AnchorResolver.TAB_IMPL, "destroyInternal", listOf("Z"), "I")
        graph.addMethod(AnchorResolver.TAB_IMPL, "isDestroyed", emptyList(), "Z")
        graph.addMethod(AnchorResolver.TAB_IMPL, "getWebContents", emptyList(), ClassGraph.descriptor(AnchorResolver.WEB_CONTENTS))
        graph.addMethod(AnchorResolver.TAB_IMPL, "getProfile", emptyList(), ClassGraph.descriptor(AnchorResolver.PROFILE))
        graph.addMethod(AnchorResolver.TAB_IMPL, "isIncognito", emptyList(), "Z")
        graph.addMethod(AnchorResolver.TAB_IMPL, "getUrl", emptyList(), ClassGraph.descriptor(AnchorResolver.GURL))
        // WebContents + observer + navigation
        graph.addClass(AnchorResolver.WEB_CONTENTS, interfaces = listOf("android.os.Parcelable"))
        graph.addMethod(AnchorResolver.WEB_CONTENTS, "isIncognito", emptyList(), "Z")
        graph.addMethod(AnchorResolver.WEB_CONTENTS, "isDestroyed", emptyList(), "Z")
        graph.addMethod(AnchorResolver.WEB_CONTENTS, "getMainFrame", emptyList(), ClassGraph.descriptor(AnchorResolver.RENDER_FRAME_HOST))
        graph.addClass(AnchorResolver.OBSERVER_PROXY, superName = "z8v")
        graph.addMethod(
            AnchorResolver.OBSERVER_PROXY, "getFromWebContents",
            listOf(ClassGraph.descriptor(AnchorResolver.WEB_CONTENTS)),
            ClassGraph.descriptor(AnchorResolver.OBSERVER_PROXY),
            ClassGraph.ACC_PUBLIC or ClassGraph.ACC_STATIC,
        )
        graph.addMethod(AnchorResolver.OBSERVER_PROXY, "titleWasSet", listOf("Ljava/lang/String;"), "V")
        graph.addMethod(
            AnchorResolver.OBSERVER_PROXY, "didStartNavigationInPrimaryMainFrame",
            listOf(ClassGraph.descriptor(AnchorResolver.NAVIGATION_HANDLE)), "V",
        )
        graph.addMethod(
            AnchorResolver.OBSERVER_PROXY, "didFinishNavigationInPrimaryMainFrame",
            listOf(ClassGraph.descriptor(AnchorResolver.NAVIGATION_HANDLE)), "V",
        )
        graph.addMethod(AnchorResolver.OBSERVER_PROXY, "primaryPageChanged", listOf(ClassGraph.descriptor(AnchorResolver.PAGE)), "V")
        graph.addMethod(
            AnchorResolver.OBSERVER_PROXY, "documentLoadedInPrimaryMainFrame",
            listOf(ClassGraph.descriptor(AnchorResolver.PAGE), "I", "I", "I"), "V",
        )
        graph.addMethod(AnchorResolver.OBSERVER_PROXY, "primaryMainDocumentElementAvailable", emptyList(), "V")
        graph.addMethod(
            AnchorResolver.OBSERVER_PROXY, "didFinishLoadInPrimaryMainFrame",
            listOf(
                ClassGraph.descriptor(AnchorResolver.PAGE), "I", "I", ClassGraph.descriptor(AnchorResolver.GURL), "Z", "I",
            ), "V",
        )
        graph.addMethod(AnchorResolver.OBSERVER_PROXY, "webContentsDestroyed", emptyList(), "V")
        graph.addMethod(AnchorResolver.OBSERVER_PROXY, "primaryMainFrameRenderProcessGone", listOf("I"), "V")
        graph.addMethod(AnchorResolver.OBSERVER_PROXY, "renderFrameCreated", listOf("I", "I"), "V")
        graph.addMethod(AnchorResolver.OBSERVER_PROXY, "renderFrameDeleted", listOf("I", "I"), "V")
        // RenderFrameHost + impl + callback + GURL + id class
        graph.addClass(AnchorResolver.RENDER_FRAME_HOST, ClassGraph.ACC_PUBLIC or ClassGraph.ACC_INTERFACE or ClassGraph.ACC_ABSTRACT)
        graph.addMethod(
            AnchorResolver.RENDER_FRAME_HOST, "executeJavaScriptInIsolatedWorld",
            listOf("Ljava/lang/String;", ClassGraph.descriptor(AnchorResolver.JAVASCRIPT_CALLBACK)), "V",
            ClassGraph.ACC_PUBLIC or ClassGraph.ACC_ABSTRACT,
        )
        graph.addMethod(
            AnchorResolver.RENDER_FRAME_HOST, "getGlobalRenderFrameHostId",
            emptyList(), "Lwsb;", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_ABSTRACT,
        )
        graph.addMethod(AnchorResolver.RENDER_FRAME_HOST, "isIncognito", emptyList(), "Z", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_ABSTRACT)
        graph.addMethod(AnchorResolver.RENDER_FRAME_HOST, "c", emptyList(), "Ljava/util/List;", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_ABSTRACT)
        graph.addClass(AnchorResolver.RENDER_FRAME_HOST_IMPL, interfaces = listOf(AnchorResolver.RENDER_FRAME_HOST))
        graph.addMethod(
            AnchorResolver.RENDER_FRAME_HOST_IMPL, "executeJavaScriptInIsolatedWorld",
            listOf("Ljava/lang/String;", ClassGraph.descriptor(AnchorResolver.JAVASCRIPT_CALLBACK)), "V",
        )
        graph.addMethod(AnchorResolver.RENDER_FRAME_HOST_IMPL, "e", emptyList(), ClassGraph.descriptor(AnchorResolver.GURL))
        graph.addMethod(AnchorResolver.RENDER_FRAME_HOST_IMPL, "getGlobalRenderFrameHostId", emptyList(), "Lwsb;")
        graph.addClass("wsb")
        graph.addField("wsb", "a", "I", 0x11)
        graph.addField("wsb", "b", "I", 0x11)
        graph.addClass(AnchorResolver.JAVASCRIPT_CALLBACK, ClassGraph.ACC_PUBLIC or ClassGraph.ACC_INTERFACE or ClassGraph.ACC_ABSTRACT)
        graph.addMethod(
            AnchorResolver.JAVASCRIPT_CALLBACK, "a", listOf("Ljava/lang/String;"), "V",
            ClassGraph.ACC_PUBLIC or ClassGraph.ACC_ABSTRACT,
        )
        graph.addClass(AnchorResolver.GURL)
        graph.addMethod(AnchorResolver.GURL, "<init>", listOf("Ljava/lang/String;"), "V")
        graph.addField(AnchorResolver.GURL, "a", "Ljava/lang/String;")
        graph.addField(AnchorResolver.GURL, "b", "Z")
        graph.addMethod(AnchorResolver.GURL, "k", emptyList(), "Ljava/lang/String;")
        graph.addMethod(AnchorResolver.GURL, "g", emptyList(), "Ljava/lang/String;")
        graph.addMethod(AnchorResolver.GURL, "h", emptyList(), "Ljava/lang/String;")
        // Common support classes referenced by descriptors
        graph.addClass(AnchorResolver.PROFILE)
        graph.addClass(AnchorResolver.NAVIGATION_HANDLE)
        graph.addClass(AnchorResolver.PAGE)
        return graph
    }

    @Test
    fun resolvesHostAnchorsFromStructureAlone() {
        val set = AnchorResolver.resolve(hostGraph())
        assertFalse(set.catalogBuild)
        for (id in listOf(
            AnchorId.TAB_IMPL_CLASS, AnchorId.TAB_SHOW, AnchorId.TAB_DESTROY, AnchorId.TAB_IS_DESTROYED,
            AnchorId.TAB_WEB_CONTENTS, AnchorId.TAB_PROFILE, AnchorId.TAB_IS_INCOGNITO, AnchorId.TAB_URL,
            AnchorId.CONTENTS_CLASS, AnchorId.CONTENTS_IS_INCOGNITO, AnchorId.CONTENTS_IS_DESTROYED,
            AnchorId.CONTENTS_MAIN_FRAME, AnchorId.OBSERVER_PROXY, AnchorId.OBSERVER_TITLE_SET,
            AnchorId.OBSERVER_NAV_START, AnchorId.OBSERVER_NAV_FINISH, AnchorId.OBSERVER_PRIMARY_PAGE_CHANGED,
            AnchorId.OBSERVER_DOCUMENT_LOADED, AnchorId.OBSERVER_ELEMENT_AVAILABLE, AnchorId.OBSERVER_FINISH_LOAD,
            AnchorId.OBSERVER_CONTENTS_DESTROYED, AnchorId.OBSERVER_RENDER_PROCESS_GONE,
            AnchorId.OBSERVER_FRAME_CREATED, AnchorId.OBSERVER_FRAME_DELETED, AnchorId.FRAME_CLASS,
            AnchorId.FRAME_IMPL_CLASS, AnchorId.FRAME_HOST_ID, AnchorId.FRAME_HOST_ID_FIELD_A,
            AnchorId.FRAME_HOST_ID_FIELD_B, AnchorId.FRAME_COMMITTED_URL, AnchorId.FRAME_IS_INCOGNITO,
            AnchorId.FRAME_EXECUTE_ISOLATED, AnchorId.FRAME_CHILD_FRAMES, AnchorId.JAVASCRIPT_CALLBACK,
            AnchorId.JAVASCRIPT_CALLBACK_METHOD, AnchorId.GURL_CLASS, AnchorId.GURL_CONSTRUCTOR,
            AnchorId.GURL_SPEC_FIELD, AnchorId.GURL_VALID_FIELD,
        )) {
            assertTrue("$id should resolve: ${set[id]}", set[id].resolved)
        }
        assertEquals(AnchorFailure.NONE, set[AnchorId.TAB_DESTROY].failure)
        assertEquals("BOOL_TO_INT", set[AnchorId.TAB_DESTROY].detail)
        assertEquals("a", set[AnchorId.FRAME_HOST_ID_FIELD_A].memberName)
        assertEquals("b", set[AnchorId.FRAME_HOST_ID_FIELD_B].memberName)
        assertEquals("e", set[AnchorId.FRAME_COMMITTED_URL].memberName)
        assertEquals("Lwsb;", set[AnchorId.FRAME_HOST_ID].returnDescriptor)
        assertEquals("executeJavaScriptInIsolatedWorld", set[AnchorId.FRAME_EXECUTE_ISOLATED].memberName)
    }

    @Test
    fun ambiguousAnchorsAreRefused() {
        val graph = hostGraph()
        graph.addMethod(AnchorResolver.RENDER_FRAME_HOST_IMPL, "f2", emptyList(), ClassGraph.descriptor(AnchorResolver.GURL))
        val set = AnchorResolver.resolve(graph)
        assertEquals(AnchorFailure.AMBIGUOUS, set[AnchorId.FRAME_COMMITTED_URL].failure)
        assertFalse(set[AnchorId.FRAME_COMMITTED_URL].resolved)
    }

    @Test
    fun missingMembersFailClosed() {
        val graph = hostGraph()
        val set = AnchorResolver.resolve(graph)
        // GURL canonical needs the audited name; without a catalog build it must stay unresolved.
        assertEquals(AnchorFailure.AMBIGUOUS, set[AnchorId.GURL_CANONICAL].failure)
        assertFalse(set[AnchorId.GURL_CANONICAL].resolved)
        assertTrue(set[AnchorId.GURL_CANONICAL].candidates >= 3)
    }

    @Test
    fun auditedNameResolvesCanonicalAccessorOnlyWithCatalog() {
        val graph = hostGraph()
        val ticket = AdapterProfile(
            target = ChromeBuildTarget("158.0.8127.107", 812710704L, HostAdapterCatalog.SIGNER_SHA256),
            menu = HostAdapterCatalog.menuProfile("158.0.8127.107", 812710704L)!!,
            host = HostAnchorProfile(hostIdClass = "wsb", tabDestroy = TabDestroyShape.BOOL_TO_INT),
            evidence = BuildEvidence.AUDITED,
        )
        val set = AnchorResolver.resolve(graph, catalog = ticket)
        assertTrue(set[AnchorId.GURL_CANONICAL].resolved)
        assertEquals("k", set[AnchorId.GURL_CANONICAL].memberName)
        assertEquals(BindingEvidence.CATALOG_EXACT, set[AnchorId.GURL_CANONICAL].evidence)
    }

    @Test
    fun structuralFallbackFindsHostIdWithoutAccessorName() {
        val graph = hostGraph()
        // Rename the accessor: the obfuscated build may not keep the stable name.
        val target = "org.chromium.content_public.browser.RenderFrameHost"
        graph.addClass(target, ClassGraph.ACC_INTERFACE or ClassGraph.ACC_ABSTRACT)
        graph.addMethod(target, "q", emptyList(), "Lwsb;", ClassGraph.ACC_ABSTRACT)
        graph.addMethod(
            target, "executeJavaScriptInIsolatedWorld",
            listOf("Ljava/lang/String;", ClassGraph.descriptor(AnchorResolver.JAVASCRIPT_CALLBACK)), "V",
            ClassGraph.ACC_ABSTRACT,
        )
        val set = AnchorResolver.resolve(graph)
        assertTrue(set[AnchorId.FRAME_HOST_ID].resolved)
        assertEquals("Lwsb;", set[AnchorId.FRAME_HOST_ID].returnDescriptor)
        // Two indexed-int classes would be ambiguous.
        graph.addClass("xq")
        graph.addField("xq", "a", "I")
        graph.addField("xq", "b", "I")
        val ambiguous = AnchorResolver.resolve(graph)
        assertEquals(AnchorFailure.AMBIGUOUS, ambiguous[AnchorId.FRAME_HOST_ID].failure)
    }

    @Test
    fun destroyShapeIsDetectedNotPinned() {
        val graph = FakeClassGraph()
        graph.addClass(AnchorResolver.TAB_IMPL)
        graph.addMethod(AnchorResolver.TAB_IMPL, "destroyInternal", listOf("I", "Z"), "Z")
        val set = AnchorResolver.resolve(graph)
        assertTrue(set[AnchorId.TAB_DESTROY].resolved)
        assertEquals("INT_BOOL_TO_BOOL", set[AnchorId.TAB_DESTROY].detail)
    }

    @Test
    fun unknownBuildHasStableResolverVersion() {
        assertEquals(2, AnchorResolver.VERSION)
        val set = AnchorResolver.resolve(hostGraph(), versionName = "159.0.1.1", versionCode = 1L)
        assertEquals(2, set.resolverVersion)
        assertFalse(set.catalogBuild)
    }

    @Test
    fun everyAnchorHasABindingAndSummaryIsBounded() {
        val set = AnchorResolver.resolve(hostGraph())
        assertEquals(AnchorId.entries.size, set.bindings.size)
        val summary = set.summary()
        assertTrue(summary.length <= 1024)
        assertNotNull(set[AnchorId.MENU_ACTIVITY].detail)
    }

    /**
     * Unknown-build menu resolution: two equally shaped key holders; the one whose `<clinit>`
     * writes the stable Chromium key constants is selected without any audited name.
     */
    @Test
    fun keySetIsSelectedByStableMenuKeyConstants() {
        val graph = menuGraph()
        graph.addClass("k2x", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_ABSTRACT)
        graph.addField("k2x", "a", "Lkey;", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_STATIC)
        graph.addField("k2x", "b", "Lkey;", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_STATIC)
        graph.addField("k2x", "l", "Lkey;", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_STATIC)
        graph.addMethod("k2x", "<clinit>", emptyList(), "V", ClassGraph.ACC_STATIC)
        val set = AnchorResolver.resolve(graph)
        assertFalse(set.catalogBuild)
        assertTrue(set[AnchorId.MENU_KEY_SET].resolved)
        assertEquals("keys", set[AnchorId.MENU_KEY_SET].className)
        assertEquals("a", set[AnchorId.MENU_ID_KEY].memberName)
        assertEquals("b", set[AnchorId.MENU_TITLE_KEY].memberName)
        assertEquals("l", set[AnchorId.MENU_ICON_KEY].memberName)
    }

    @Test
    fun ambiguousKeySetsWithoutConstantsAreRefused() {
        val graph = menuGraph()
        graph.addClass("k2x", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_ABSTRACT)
        graph.addField("k2x", "a", "Lkey;", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_STATIC)
        graph.addField("k2x", "b", "Lkey;", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_STATIC)
        graph.addField("k2x", "l", "Lkey;", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_STATIC)
        graph.addMethod("k2x", "<clinit>", emptyList(), "V", ClassGraph.ACC_STATIC)
        // Remove the constant evidence from both shaped key holders.
        graph.clearStaticConstants("keys")
        val set = AnchorResolver.resolve(graph)
        assertEquals(AnchorFailure.AMBIGUOUS, set[AnchorId.MENU_KEY_SET].failure)
    }

    @Test
    fun itemFactoryIsChosenByTheDelegatesCallSite() {
        val graph = menuGraph()
        // A second, equally shaped factory: only the one the delegate's build methods call wins.
        graph.addMethod(
            "helper", "m",
            listOf(AnchorResolver.PROPERTY_MODEL_DESC, "Z"), "Litem;",
            ClassGraph.ACC_PUBLIC or ClassGraph.ACC_STATIC,
        )
        graph.addMethodEvidence(
            "helper", "m",
            calls = listOf(ClassGraph.CallEvidence("item", "<init>")),
        )
        graph.addMethodEvidence(
            "deleg", "f",
            calls = listOf(ClassGraph.CallEvidence("helper", "n")),
        )
        val set = AnchorResolver.resolve(graph)
        assertTrue(set[AnchorId.MENU_ITEM_FACTORY].resolved)
        assertEquals("n", set[AnchorId.MENU_ITEM_FACTORY].memberName)
    }

    @Test
    fun gurlCanonicalIsFoundByBodyBehavior() {
        val graph = hostGraph()
        // The audited accessor shape: read spec, test String.isEmpty(), return the spec.
        graph.addMethodEvidence(
            AnchorResolver.GURL, "k",
            fields = listOf(ClassGraph.FieldEvidence(AnchorResolver.GURL, "a", "Ljava/lang/String;", false)),
            calls = listOf(ClassGraph.CallEvidence("java.lang.String", "isEmpty")),
            strings = listOf(""),
        )
        val set = AnchorResolver.resolve(graph)
        assertFalse(set.catalogBuild)
        assertTrue(set[AnchorId.GURL_CANONICAL].resolved)
        assertEquals("k", set[AnchorId.GURL_CANONICAL].memberName)
        assertEquals(BindingEvidence.STRUCTURAL_UNIQUE, set[AnchorId.GURL_CANONICAL].evidence)
    }

    @Test
    fun gurlCanonicalWithoutBodyEvidenceStaysRefused() {
        // hostGraph has no body evidence and no catalog: ambiguous, never guessed by name.
        val set = AnchorResolver.resolve(hostGraph())
        assertEquals(AnchorFailure.AMBIGUOUS, set[AnchorId.GURL_CANONICAL].failure)
    }

    /** Menu anchors resolve from structure; only the key holder carries constant evidence. */
    private fun menuGraph(): FakeClassGraph {
        val graph = FakeClassGraph()
        graph.addClass(AnchorResolver.ACTIVITY)
        graph.addMethod(
            AnchorResolver.ACTIVITY, "S2",
            listOf("I", "Z", AnchorResolver.BUNDLE, "Lact;"), "Z",
            ClassGraph.ACC_PUBLIC,
        )
        graph.addMethod(AnchorResolver.ACTIVITY, "i2", emptyList(), "Ldeleg;")
        graph.addClass("deleg", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_ABSTRACT)
        graph.addField("deleg", "a", AnchorResolver.CONTEXT)
        graph.addField("deleg", "c", AnchorResolver.PROVIDER_DESC)
        graph.addField("deleg", "q", "Ltheme;")
        graph.addMethod("deleg", "f", emptyList(), "Llst;", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_ABSTRACT)
        graph.addClass("theme")
        graph.addClass("helper")
        graph.addMethod("helper", "a", listOf("Ltheme;", "I", "Z"), "Lbuilder;", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_STATIC)
        graph.addMethod("helper", "n", listOf(AnchorResolver.PROPERTY_MODEL_DESC, "Z"), "Litem;", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_STATIC)
        graph.addClass("builder")
        graph.addMethod("builder", "<init>", listOf("[Lkey;"), "V")
        graph.addMethod("builder", "a", emptyList(), AnchorResolver.PROPERTY_MODEL_DESC)
        graph.addClass("key")
        graph.addClass("keys", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_ABSTRACT)
        graph.addField("keys", "a", "Lkey;", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_STATIC)
        graph.addField("keys", "b", "Lkey;", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_STATIC)
        graph.addField("keys", "l", "Lkey;", ClassGraph.ACC_PUBLIC or ClassGraph.ACC_STATIC)
        graph.addMethod("keys", "<clinit>", emptyList(), "V", ClassGraph.ACC_STATIC)
        graph.addStaticConstants("keys", mapOf("a" to "MENU_ITEM_ID", "b" to "TITLE", "l" to "ICON"))
        graph.addClass("item")
        graph.addField("item", "a", "I")
        graph.addField("item", "b", AnchorResolver.PROPERTY_MODEL_DESC)
        graph.addClass("lst")
        graph.addMethod("lst", "size", emptyList(), "I")
        graph.addMethod("lst", "get", listOf("I"), AnchorResolver.OBJECT)
        graph.addMethod("lst", "add", listOf("I", AnchorResolver.OBJECT), "V")
        graph.addClass(AnchorResolver.PROPERTY_MODEL)
        graph.addField(AnchorResolver.PROPERTY_MODEL, "b", AnchorResolver.MAP)
        graph.addMethod(
            AnchorResolver.PROPERTY_MODEL, "s",
            listOf("Lkey;", AnchorResolver.OBJECT), "V",
        )
        graph.addClass(AnchorResolver.TAB, ClassGraph.ACC_PUBLIC or ClassGraph.ACC_INTERFACE or ClassGraph.ACC_ABSTRACT)
        graph.addMethod(AnchorResolver.TAB, "getUrl", emptyList(), AnchorResolver.GURL_DESC)
        graph.addMethod(AnchorResolver.TAB, "isIncognito", emptyList(), "Z")
        graph.addClass(AnchorResolver.ACTIVITY_TAB_PROVIDER)
        graph.addMethod(AnchorResolver.ACTIVITY_TAB_PROVIDER, "f", emptyList(), AnchorResolver.TAB_DESC)
        graph.addClass(AnchorResolver.GURL)
        graph.addMethod(AnchorResolver.GURL, "k", emptyList(), AnchorResolver.STRING)
        return graph
    }
}
