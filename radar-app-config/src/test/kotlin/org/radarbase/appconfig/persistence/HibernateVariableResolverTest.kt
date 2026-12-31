package org.radarbase.appconfig.persistence

import com.hazelcast.map.IMap
import jakarta.inject.Provider
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.radarbase.lang.expression.QualifiedId
import org.radarbase.lang.expression.SimpleScope
import org.radarbase.lang.expression.toVariable
import java.util.UUID
import java.util.function.Function

class HibernateVariableResolverTest : RepositoryTest() {
    private val scope = SimpleScope("global")

    /**
     * The dev seed data inserts rows with ids from the identity column, without advancing
     * config_id_sequence that Hibernate uses. Move the sequence past them to avoid id clashes.
     */
    @BeforeAll
    fun advanceIdSequence() {
        em.transaction.begin()
        em.createNativeQuery("ALTER SEQUENCE $SCHEMA_NAME.config_id_sequence RESTART WITH 10000").executeUpdate()
        em.transaction.commit()
    }

    /** Each test uses its own clientId, because the in-memory database is shared. */
    private fun newResolver(): HibernateVariableResolver {
        val cache = mock<IMap<String, LongArray>>()
        whenever(cache.computeIfAbsent(any(), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            (it.arguments[1] as Function<String, LongArray>).apply(it.arguments[0] as String)
        }
        return HibernateVariableResolver(
            Provider { em },
            "client-${UUID.randomUUID()}",
            cache,
            MockAsyncCoroutineService(),
            "tester",
        )
    }

    private fun config(vararg entries: Pair<String, String>) =
        entries.asSequence().map { (k, v) -> QualifiedId(k) to v.toVariable() }

    @Test
    fun replaceRemovesOmittedConfig() = runBlocking {
        val resolver = newResolver()
        resolver.replace(scope, null, config("a" to "1", "b" to "2", "c" to "3"))
        resolver.replace(scope, null, config("a" to "1", "b" to "2"))

        val all = resolver.resolveAll(listOf(scope), null).map { it.id.asString() }.toSet()
        assertEquals(setOf("a", "b"), all)

        // list() returns ids of the form <clientId>.<name>
        val listed = resolver.list(listOf(scope), null).map { it.names.last() }.toSet()
        assertEquals(setOf("a", "b"), listed)

        assertThrows<NoSuchFieldError> { runBlocking { resolver.resolve(listOf(scope), QualifiedId("c")) } }
        Unit
    }

    @Test
    fun deletedConfigKeepsHistory() = runBlocking {
        val resolver = newResolver()
        resolver.replace(scope, null, config("a" to "1", "c" to "3"))
        resolver.replace(scope, null, config("a" to "1"))

        // The tombstone is not exposed as a version, but the original version remains available.
        val versions = resolver.resolveVersions(listOf(scope), QualifiedId("c")).toList()
        assertEquals(listOf(1), versions.map { it.version })
        assertEquals("3", versions.single().variable.asOptString())
    }

    @Test
    fun recreatedConfigContinuesVersioning() = runBlocking {
        val resolver = newResolver()
        resolver.replace(scope, null, config("c" to "3"))
        resolver.replace(scope, null, config())
        resolver.replace(scope, null, config("c" to "4"))

        val resolved = resolver.resolve(listOf(scope), QualifiedId("c"))
        assertEquals("4", resolved.variable.asOptString())
        // version 1 = original, version 2 = tombstone, version 3 = re-created
        assertEquals(3, resolved.version)
    }

    @Test
    fun replaceWithPrefixOnlyRemovesConfigWithinPrefix() = runBlocking {
        val resolver = newResolver()
        resolver.replace(scope, null, config("x.a" to "1", "x.b" to "2", "y.a" to "3"))
        resolver.replace(scope, QualifiedId("x"), config("x.a" to "1"))

        val all = resolver.resolveAll(listOf(scope), null).map { it.id.asString() }.toSet()
        assertEquals(setOf("x.a", "y.a"), all)
    }

    @Test
    fun deletedConfigIsNotDeletedTwice() = runBlocking {
        val resolver = newResolver()
        resolver.replace(scope, null, config("a" to "1", "c" to "3"))
        resolver.replace(scope, null, config("a" to "1"))
        resolver.replace(scope, null, config("a" to "1"))
        resolver.replace(scope, null, config("c" to "5"))

        // 1 = original, 2 = tombstone, 3 = re-created; no extra tombstone from the repeated replace
        assertEquals(3, resolver.resolve(listOf(scope), QualifiedId("c")).version)
        assertTrue(resolver.resolveAll(listOf(scope), null).none { it.id.asString() == "a" })
    }
}
