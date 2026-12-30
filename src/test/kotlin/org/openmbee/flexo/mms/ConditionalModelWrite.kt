package org.openmbee.flexo.mms

import io.kotest.assertions.ktor.client.shouldHaveStatus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.client.request.*
import io.ktor.http.*
import org.openmbee.flexo.mms.util.*

class ConditionalModelWrite : ModelAny() {
    init {
        for (load in listOf(false, true)) {
            val route = if (load) "graph" else "update"
            "$route checks If-Match against the previous branch tag only" {
                testApplication {
                    val previous = httpGet(masterBranchPath) {}.headers[HttpHeaders.ETag]!!
                    val expected = "\"${previous.trim('"')}\""
                    val path = "$masterBranchPath/$route"
                    val accepted = if (load) {
                        httpPut(path) {
                            header(HttpHeaders.IfMatch, expected)
                            setTurtleBody(loadAliceRex)
                        }
                    } else {
                        httpPost(path) {
                            header(HttpHeaders.IfMatch, expected)
                            setSparqlUpdateBody(insertAliceRex)
                        }
                    }
                    val current = httpGet(masterBranchPath) {}.headers[HttpHeaders.ETag]!!
                    current shouldNotBe previous
                    accepted shouldHaveStatus (if (load) HttpStatusCode.OK else HttpStatusCode.Created)
                    accepted.headers[HttpHeaders.ETag] shouldBe current
                    val rejected = if (load) {
                        httpPut(path) {
                            header(HttpHeaders.IfMatch, expected)
                            setTurtleBody("<urn:a> <urn:b> <urn:c> .")
                        }
                    } else {
                        httpPost(path) {
                            header(HttpHeaders.IfMatch, expected)
                            setSparqlUpdateBody(insertBobFluffy)
                        }
                    }
                    rejected shouldHaveStatus HttpStatusCode.PreconditionFailed
                    httpGet(masterBranchPath) {}.headers[HttpHeaders.ETag] shouldBe current
                }
            }
        }
    }
}
