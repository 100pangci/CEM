package dev.cem.runtime.permissions

import dev.cem.contract.DocumentKey
import dev.cem.contract.ExecutionScope
import dev.cem.contract.ExtensionInstallation
import dev.cem.contract.FrameKey
import dev.cem.contract.InstallationRef
import dev.cem.contract.ProfileKey
import dev.cem.contract.TransportSessionId
import dev.cem.runtime.manifest.MatchPattern
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionManagerTest {
    private val ref = InstallationRef(ExtensionInstallation("extension", "install"), 1)
    private val scope = ExecutionScope(TransportSessionId("session"), ProfileKey("profile"), FrameKey("main"), DocumentKey("document"), ref)
    private val permissions = PermissionManager()

    @Test fun declaredAndUserGrantedApiPermissionsAreBothRequired() {
        val grants = PermissionManager.Snapshot(ref, setOf("required"), setOf("declaredOptional", "notDeclared"), setOf("declaredOptional"))
        assertTrue(permissions.allowsApi(scope, grants, "declaredOptional"))
        assertFalse(permissions.allowsApi(scope, grants, "required"))
        assertFalse(permissions.allowsApi(scope, grants, "notDeclared"))
        assertFalse(permissions.allowsApi(scope.copy(profile = ProfileKey("private", incognito = true)), grants, "declaredOptional"))
        assertFalse(permissions.allowsApi(scope.copy(installation = ref.copy(generation = 2)), grants, "declaredOptional"))
    }

    @Test fun hostAccessIsTheIntersectionOfDeclarationAndGrant() {
        val grants = PermissionManager.Snapshot(ref, emptySet(), emptySet(),
            requestedHosts = listOf(MatchPattern.parse("https://*.example.test/*")),
            grantedHosts = listOf(MatchPattern.parse("https://granted.example.test/*"), MatchPattern.parse("https://foreign.test/*")),
        )
        assertTrue(permissions.allowsSite(scope, grants, "https://granted.example.test/path"))
        assertFalse(permissions.allowsSite(scope, grants, "https://other.example.test/path"))
        assertFalse(permissions.allowsSite(scope, grants, "https://foreign.test/path"))
    }

    @Test fun temporaryGrantIsBoundToDocumentProfileOriginAndInstallRevision() {
        val grants = PermissionManager.Snapshot(ref, setOf("activeTab"), setOf("activeTab"))
        assertFalse(permissions.allowsSite(scope, grants, "https://example.test/"))
        assertTrue(permissions.grantActiveTab(scope, grants, "https://example.test/first"))
        assertTrue(permissions.allowsSite(scope, grants, "https://example.test:443/second"))
        assertFalse(permissions.allowsSite(scope, grants, "https://example.test:444/"))
        assertFalse(permissions.allowsSite(scope, grants, "http://example.test/"))
        assertFalse(permissions.allowsSite(scope.copy(profile = ProfileKey("other")), grants, "https://example.test/"))
        assertFalse(permissions.allowsSite(scope.copy(document = DocumentKey("new")), grants, "https://example.test/"))
        assertFalse(permissions.allowsSite(scope.copy(frame = FrameKey("child")), grants, "https://example.test/"))
        assertFalse(permissions.allowsSite(scope, PermissionManager.Snapshot(ref, setOf("activeTab"), emptySet()), "https://example.test/"))
        permissions.revokeDocument(scope.session, scope.profile, scope.frame, scope.document)
        assertFalse(permissions.allowsSite(scope, grants, "https://example.test/"))
    }
}
