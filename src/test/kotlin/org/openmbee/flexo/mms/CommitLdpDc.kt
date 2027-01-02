package org.openmbee.flexo.mms

import io.kotest.matchers.shouldBe
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.ApplicationTestBuilder
import org.apache.jena.sparql.exec.http.UpdateExecutionHTTP
import org.openmbee.flexo.mms.util.*


class CommitLdpDc : CommitAny() {
    init {
        LinkedDataPlatformDirectContainerTests(
            basePath = basePathCommits,
            resourceId = "toBeReplaced",
            validBodyForCreate = "",
            resourceCreator = {
                commitModel("$demoRepoPath/branches/master", """
                    insert data { <urn:some> <urn:thing> <urn:here> . }
                """.trimIndent())
            },
            useCreatorLocationForResource = true,
        ) {
            read({ commitModel("$demoRepoPath/branches/master", """
                    insert data { <urn:some1> <urn:thing1> <urn:here1> . }
                """.trimIndent())}
            ) { bundle ->
                if (bundle.createdOthers.isEmpty()) {
                    bundle.response includesTriples {
                        validateCommitTriples(basePathCommits, bundle.createdBase.headers[HttpHeaders.Location]!!)
                    }
                }
                else {
                    bundle.response includesTriples {
                        bundle.createdOthers.forEach {
                            validateCommitTriples(basePathCommits, it.headers[HttpHeaders.Location]!!)
                        }
                    }
                }
            }

            patch()
        }

        "commit-specific policies remain visible without granting collection access" {
            testApplication {
                val created = commitModel("$demoRepoPath/branches/master", """
                    insert data { <urn:demo> <urn:value> <urn:first> . }
                """.trimIndent())
                val commit = created.headers[HttpHeaders.Location]!!
                val path = commit.removePrefix(ROOT_CONTEXT)
                val policies = setOf("urn:policy:one", "urn:policy:two")
                UpdateExecutionHTTP.service(backend.getUpdateUrl()).update("""
                    prefix mms: <https://mms.openmbee.org/rdf/ontology/>
                    insert data {
                        graph <$ROOT_CONTEXT/graphs/AccessControl.Definitions> {
                            <urn:role:read> a mms:Role ;
                                mms:permits <https://mms.openmbee.org/rdf/objects/Permission.ReadCommit> .
                        }
                        graph <$ROOT_CONTEXT/graphs/AccessControl.Policies> {
                            ${policies.joinToString("\n") { policy ->
                                "<$policy> a mms:Policy ; mms:subject <${userIri("anon")}> ; " +
                                    "mms:scope <$commit> ; mms:role <urn:role:read> ."
                            }}
                        }
                    }
                """.trimIndent()).execute()

                val item = client.get(path) { header(HttpHeaders.Authorization, authorization(anonAuth)) }
                item.status shouldBe HttpStatusCode.OK
                item includesTriples {
                    val context = model.getResource(MMS_URNS.SUBJECT.context)
                    context.listProperties(MMS.appliedPolicy).toList().map { it.resource.uri }.toSet() shouldBe policies
                    validateCommitTriples(basePathCommits, commit)
                }
                val head = client.head(path) { header(HttpHeaders.Authorization, authorization(anonAuth)) }
                head.status shouldBe HttpStatusCode.NoContent
                head.headers[HttpHeaders.ETag] shouldBe item.headers[HttpHeaders.ETag]!!
                for (method in listOf(HttpMethod.Head, HttpMethod.Get)) {
                    client.request(basePathCommits) {
                        this.method = method
                        header(HttpHeaders.Authorization, authorization(anonAuth))
                    }.status shouldBe HttpStatusCode.Forbidden
                }
            }
        }

        "commit path only allow head get and patch" {
            testApplication {
                val call = commitModel("$demoRepoPath/branches/master", """
                    insert data { <urn:some> <urn:thing> <urn:here> . }
                """.trimIndent())
                val path = call.headers[HttpHeaders.Location]!!.removePrefix(ROOT_CONTEXT)
                onlyAllowsMethods(path, setOf(
                    HttpMethod.Head,
                    HttpMethod.Get,
                    HttpMethod.Patch
                ))
            }
        }

        "base path only allow head get" {
            testApplication {
                onlyAllowsMethods(basePathCommits, setOf(
                    HttpMethod.Head,
                    HttpMethod.Get,
                ))
            }
        }
    }
}