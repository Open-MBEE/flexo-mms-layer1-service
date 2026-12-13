package org.openmbee.flexo.mms

import io.kotest.assertions.ktor.client.shouldHaveStatus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.ApplicationTestBuilder
import org.apache.jena.vocabulary.DCTerms
import org.apache.jena.vocabulary.RDF
import org.apache.jena.vocabulary.XSD
import org.openmbee.flexo.mms.util.*

class ModelLoad : ModelAny() {
    suspend fun HttpResponse.validateModelLoadResponse() {
        this shouldHaveStatus HttpStatusCode.OK
        val commit = this.headers[HttpHeaders.Location]
        commit.shouldNotBeBlank()
        val etag = this.headers[HttpHeaders.ETag]
        etag.shouldNotBeBlank()
        this includesTriples {
            subject(commit!!) {
                includes(
                    RDF.type exactly MMS.Commit,
                    MMS.submitted hasDatatype XSD.dateTime,
                    MMS.parent startsWith localIri("$demoCommitsPath/").iri,
                    MMS.data startsWith localIri("$demoCommitsPath/").iri,
                    MMS.createdBy exactly localIri("/users/root").iri
                )
            }
        }
    }

    // an empty diff creates no commit: the response must describe the commit the branch already points to
    suspend fun HttpResponse.validateModelLoadNoChangeResponse(expectedCommit: String, expectedEtag: String) {
        this shouldHaveStatus HttpStatusCode.OK
        this.headers[HttpHeaders.Location] shouldBe expectedCommit
        this.headers[HttpHeaders.ETag] shouldBe expectedEtag
        this includesTriples {
            subject(expectedCommit) {
                includes(
                    RDF.type exactly MMS.Commit,
                    MMS.submitted hasDatatype XSD.dateTime,
                    MMS.createdBy exactly localIri("/users/root").iri
                )
            }
        }
    }

    init {
        "load all inserts on empty model" {
            testApplication {
                httpPut("$masterBranchPath/graph") {
                    setTurtleBody(loadAliceRex)
                }.apply {
                    validateModelLoadResponse()
                }
            }
        }

        "load no change on empty model" {
            testApplication {
                httpPut("$masterBranchPath/graph") {
                    setTurtleBody("")
                }.apply {
                    // the branch still points to the repo's root commit
                    val commit = this.headers[HttpHeaders.Location]!!
                    commit shouldStartWith localIri("$demoCommitsPath/").iri.uri
                    validateModelLoadNoChangeResponse(commit, this.headers[HttpHeaders.ETag]!!)
                    this includesTriples {
                        subject(commit) {
                            includes(MMS.etag exactly headers[HttpHeaders.ETag]!!)
                        }
                    }
                }
            }
        }

        "load all inserts on non-empty model" {
            testApplication {
                loadModel(masterBranchPath, loadAliceRex)
                httpPut("$masterBranchPath/graph") {
                    setTurtleBody("""
                        $loadAliceRex

                        :Xavier a :Person ;
                            foaf:name "Xavier" .
                    """.trimIndent())
                }.apply {
                    validateModelLoadResponse()
                }
            }
        }
/*
// at some point fuseki does not support an empty graph - this test results in a 500 from fuseki saying the loaded graph is not found
        "load all deletes on non-empty model" {
            testApplication {
                loadModel(masterBranchPath, loadAliceRex)
                httpPut("$masterBranchPath/graph") {
                    setTurtleBody("")
                }.apply {
                    validateModelLoadResponse()
                }
            }
        }
*/
        "load no change on non-empty model" {
            testApplication {
                val loaded = httpPut("$masterBranchPath/graph") {
                    setTurtleBody(loadAliceRex)
                }
                val commit = loaded.headers[HttpHeaders.Location]!!
                val etag = loaded.headers[HttpHeaders.ETag]!!

                httpPut("$masterBranchPath/graph") {
                    setTurtleBody(loadAliceRex)
                }.apply {
                    validateModelLoadNoChangeResponse(commit, etag)
                }
            }
        }

        "load both inserts and deletes on non-empty model" {
            testApplication {
                loadModel(masterBranchPath, loadAliceRex)
                httpPut("$masterBranchPath/graph") {
                    setTurtleBody("""
                        @prefix : <https://mms.openmbee.org/demos/people/>
                        @prefix foaf: <http://xmlns.com/foaf/0.1/>

                        :Xavier a :Person ;
                            foaf:name "Xavier" .
                    """.trimIndent())
                }.apply {
                    validateModelLoadResponse()
                }
            }
        }

        "model load conflict" {
            //manually add a transaction into backend
            val updateUrl = backend.getUpdateUrl()
            addDummyTransaction(updateUrl, masterBranchPath)
            testApplication {
                httpPut("$masterBranchPath/graph") {
                    setTurtleBody(loadAliceRex)
                }.apply {
                    this shouldHaveStatus HttpStatusCode.Conflict
                }
            }
        }

        "lock graph rejects other methods" {
            testApplication {
                commitModel(masterBranchPath, insertAliceRex)
                createLock(demoRepoPath, masterBranchPath, demoLockId)
                onlyAllowsMethods("$demoLockPath/graph", setOf(
                    HttpMethod.Head,
                    HttpMethod.Get,
                ))
            }
        }

        "head branch graph" {
            testApplication {
                commitModel(masterBranchPath, insertAliceRex)
                httpHead("$masterBranchPath/graph") {}.apply {
                    this shouldHaveStatus HttpStatusCode.OK
                }
            }
        }

        "get branch graph" {
            testApplication {
                commitModel(masterBranchPath, insertAliceRex)
                httpGet("$masterBranchPath/graph") {}.apply {
                    this shouldHaveStatus HttpStatusCode.OK

                    this.exclusivelyHasTriples {
                        subjectTerse(":Alice") {
                            ignoreAll()
                        }

                        subjectTerse(":Rex") {
                            ignoreAll()
                        }
                    }
                }
            }
        }

        "head lock graph" {
            testApplication {
                commitModel(masterBranchPath, insertAliceRex)
                createLock(demoRepoPath, masterBranchPath, demoLockId)
                httpHead("$demoLockPath/graph") {}.apply {
                    this shouldHaveStatus HttpStatusCode.OK
                    this.bodyAsText() shouldBe ""
                }
            }
        }

        "get lock graph" {
            testApplication {
                commitModel(masterBranchPath, insertAliceRex)
                createLock(demoRepoPath, masterBranchPath, demoLockId)
                httpGet("$demoLockPath/graph") {}.apply {
                    this shouldHaveStatus HttpStatusCode.OK

                    this.exclusivelyHasTriples {
                        subjectTerse(":Alice") {
                            ignoreAll()
                        }

                        subjectTerse(":Rex") {
                            ignoreAll()
                        }
                    }
                }
            }
        }
    }
}
