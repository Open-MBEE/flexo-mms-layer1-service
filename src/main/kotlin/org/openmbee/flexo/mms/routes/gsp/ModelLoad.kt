import io.ktor.client.request.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import io.ktor.client.statement.*
import io.ktor.http.*
import org.openmbee.flexo.mms.server.CommittedBranchTag
import io.ktor.http.content.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.utils.io.*
import org.apache.jena.rdf.model.Property
import org.apache.jena.rdf.model.Resource
import org.openmbee.flexo.mms.*
import org.openmbee.flexo.mms.routes.sparql.*
import org.openmbee.flexo.mms.server.GspLayer1Context
import org.openmbee.flexo.mms.server.GspMutateResponse

private val DEFAULT_UPDATE_CONDITIONS = BRANCH_COMMIT_CONDITIONS

suspend fun GspLayer1Context<GspMutateResponse>.loadModel() {
    // check path parameters
    parsePathParams {
        org()
        repo()
        branch()
    }

    // optional commit message (forwarded by flexo-sysmlv2 from the SysML Commit description)
    commitMessage = call.request.queryParameters["message"]

    // prep conditions
    val localConditions = DEFAULT_UPDATE_CONDITIONS.append {
        // assert HTTP preconditions
        assertPreconditions(this) {
            """
                graph mor-graph:Metadata {
                    morb: mms:etag ?__mms_etag .
                    $it
                }
            """
        }
    }
    createBranchModifyingTransaction(localConditions)
    try {
        val txnModel = validateBranchModifyingTransaction(localConditions)
        val stagingGraphIri = txnModel.listObjectsOfProperty(
            txnModel.createResource(prefixes["mt"]), MMS.TXN.stagingGraph)
            .next().asResource().uri
        val baseCommitIri = txnModel.listObjectsOfProperty(
            txnModel.createResource(prefixes["mt"]), MMS.TXN.baseCommit)
            .next().asResource().uri

        // prepare IRI for named graph to hold loaded model
        val loadGraphUri = "${prefixes["mor-graph"]}Load.$transactionId"

        // now load triples into designated load graph
        loadGraph(loadGraphUri, "$orgId/$repoId/$branchId/Load.$transactionId.ttl")
        // replace current staging graph with the already loaded model in load graph
        val commitUpdateString = genCommitUpdate(
            delete = """
                graph mor-graph:Metadata {
                    ?staging mms:graph <$stagingGraphIri> .
                }
            """,
            insert = """
                graph mor-graph:Metadata {
                    ?staging mms:graph <$loadGraphUri> . 
                }
            """,
            where = """
                graph mor-graph:Metadata {
                    morb: mms:snapshot ?staging .
                    ?staging a mms:Staging .
                }
            """
        )
        val constructCommitResponseText = diffAndFinalizeCommit(
            loadGraphUri,
            stagingGraphIri,
            baseCommitIri,
            localConditions,
            commitUpdateString)
        if (constructCommitResponseText.isBlank()) {
            //there's no diff, already responded
            deleteTransaction()
            executeSparqlUpdate("""
                drop graph <$loadGraphUri>;
            """)
            return
        }
        // sanity check
        log("Sending construct response text to client: \n$constructCommitResponseText\n")

        // response
        call.attributes.put(CommittedBranchTag, transactionId)
        call.response.header(HttpHeaders.Location, prefixes["morc"]!!)
        call.respondText(constructCommitResponseText, contentType = RdfContentTypes.Turtle)

        deleteTransaction()
        executeSparqlUpdate("""
            drop graph <$stagingGraphIri>;
        """)

        /*
        call.application.launch(Dispatchers.IO) {
            try {
                cleanupPreviousCommitLock(baseCommitIri)
            } catch (e: Exception) {
                log.warn("Failed to cleanup previous commit lock for $baseCommitIri: ${e.message}")
            }
        }
        */
    } catch(e: Exception) {
        // finally is not used here since deleteTransaction is manually called before graph deletion in the try block
        deleteTransaction()
        throw e
    }
}

