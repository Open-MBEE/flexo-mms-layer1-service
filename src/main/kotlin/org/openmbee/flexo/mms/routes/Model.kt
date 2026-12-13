package org.openmbee.flexo.mms.routes.sparql

import com.linkedin.migz.MiGzOutputStream
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.util.*
import loadModel
import org.apache.jena.rdf.model.Property
import org.apache.jena.rdf.model.Resource
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.openmbee.flexo.mms.*
import org.openmbee.flexo.mms.routes.gsp.RefType
import org.openmbee.flexo.mms.server.graphStoreProtocol
import org.openmbee.flexo.mms.routes.gsp.readModel
import java.io.ByteArrayOutputStream



/**
 * Model CRUD routing
 */
fun Route.crudModel() {
    // by branch
    graphStoreProtocol("/orgs/{orgId}/repos/{repoId}/branches/{branchId}/graph") {
        // 5.6 HEAD: check state of graph
        head {
            readModel(RefType.BRANCH)
        }

        // 5.2 GET: read graph
        get {
            readModel(RefType.BRANCH, true)
        }

        // 5.3 PUT: overwrite (load)
        put {
            loadModel()
        }

//        // 5.5 POST: merge
//        post {
//
//        }

//        // 5.7 PATCH: patch
//        patch {
//
//        }

//        // 5.4 DELETE: delete
//        delete {
//
//        }
    }

    // by lock
    graphStoreProtocol("/orgs/{orgId}/repos/{repoId}/locks/{lockId}/graph") {
        // 5.6 HEAD: check state of graph
        head {
            readModel(RefType.LOCK)
        }

        // 5.2 GET: read graph
        get {
            readModel(RefType.LOCK, true)
        }

        // otherwise, deny the method
        otherwiseNotAllowed("locks")
    }
}

/**
 *   Used by ModelCommit and ModelLoad
 *   Only add a transaction if there's no other transaction that have mms-txn:mutex morb: triple
 *   and all the conditions pass
 *
 *   ?baseCommit and ?stagingGraph, ?modelGraph should be part of the conditions pattern
*/
/**
 * Generates WHERE patterns guarding mutex acquisition on the given ref. When a TTL is
 * configured, a transaction older than the TTL is considered abandoned (its request died before
 * releasing the mutex): it does not block acquisition and is matched for deletion so the new
 * transaction steals the mutex in the same atomic update. A transaction with no mms:created
 * timestamp is treated as abandoned too.
 */
private fun AnyLayer1Context.mutexAcquisitionPatterns(ref: String): String {
    val ttlSeconds = call.application.mutexTtlSeconds

    if(ttlSeconds <= 0L) {
        return """
            filter not exists {
                graph m-graph:Transactions {
                    ?t a mms:Transaction ;
                        mms-txn:mutex ${ref}: .
                }
            }
        """
    }

    val staleThreshold = java.time.Instant.now().minusSeconds(ttlSeconds).toString()

    return """
        # match any abandoned transaction holding this mutex so it gets deleted (stolen)
        optional {
            graph m-graph:Transactions {
                ?__mms_staleTxn a mms:Transaction ;
                    mms-txn:mutex ${ref}: .
                optional {
                    ?__mms_staleTxn mms:created ?__mms_staleTxnCreated .
                }
                filter(!bound(?__mms_staleTxnCreated) || ?__mms_staleTxnCreated < "$staleThreshold"^^xsd:dateTime)
                ?__mms_staleTxn ?__mms_staleTxn_p ?__mms_staleTxn_o .
            }
        }

        # abort if a live transaction still holds this mutex
        filter not exists {
            graph m-graph:Transactions {
                ?t a mms:Transaction ;
                    mms-txn:mutex ${ref}: ;
                    mms:created ?t_created .
                filter(?t_created >= "$staleThreshold"^^xsd:dateTime)
            }
        }
    """
}

// deletes the triples of an abandoned mutex-holding transaction matched by mutexAcquisitionPatterns
private const val SPARQL_DELETE_STALE_TXN = """
    graph m-graph:Transactions {
        ?__mms_staleTxn ?__mms_staleTxn_p ?__mms_staleTxn_o .
    }
"""

suspend fun AnyLayer1Context.createBranchModifyingTransaction(conditions: ConditionsGroup): String {
    val update = buildSparqlUpdate {
        delete {
            raw(SPARQL_DELETE_STALE_TXN)
        }
        insert {
            txn("mms-txn:stagingGraph" to "?stagingGraph",
                "mms-txn:baseCommit" to "?baseCommit",
                "mms-txn:baseModelGraph" to "?modelGraph",
                "mms-txn:mutex" to "morb:")
        }
        where {
            raw(mutexAcquisitionPatterns("morb"))
            raw(conditions.requiredPatterns().joinToString("\n"))
        }
    }
    return executeSparqlUpdate(update)
}

/**
 *   Used by ModelCommit and ModelLoad
 *   Get back the transaction added in createBranchModifyingTransaction - if transaction doesn't exist, check conditions
 *   validateTransaction will throw ServerBugException if no transaction is returned but all conditions pass -
 *     the only way this can happen is if there's another transaction that prevented the create function from inserting
 *     a transaction in the first place
 */
suspend fun AnyLayer1Context.validateBranchModifyingTransaction(conditions: ConditionsGroup): KModel {
    val query = buildSparqlQuery {
        construct {
            txn()
        }
        where {
            txnOrInspections(null, conditions) {}
        }
    }
    val result = executeSparqlConstructOrDescribe(query)
    try {
        return validateTransaction(result, conditions)
    } catch (ex: ServerBugException) {
        // the conditions passed but there's no transaction, means some other transaction is in progress
        // throw 409
        throw HttpException("Another transaction is in progress", HttpStatusCode.Conflict)
    }
}

/**
 *   Used by BranchWrite and LockWrite
 *   Only add a transaction if there's no other transaction that have mms-txn:mutex morb or morl
 *   and all the conditions pass
 *
 *   ?__mms_commitSource or ?_refSource should be part of the conditions pattern
 */
suspend fun AnyLayer1Context.createRefCreatingTransaction(conditions: ConditionsGroup, ref: String, updateSetup: (SparqlParameterizer.() -> SparqlParameterizer)? = null): String {
    val update = buildSparqlUpdate {
        delete {
            raw(SPARQL_DELETE_STALE_TXN)
        }
        insert {
            txn(
                "mms-txn:commitSource" to "?__mms_commitSource",
                "mms-txn:mutex" to "${ref}:"
            )
        }
        where {
            raw(mutexAcquisitionPatterns(ref))
            raw(conditions.requiredPatterns().joinToString("\n"))
        }
    }
    return executeSparqlUpdate(update) {
        prefixes(prefixes)
        // replace IRI substitution variables
        iri(
            // user specified either ref or commit
            if (refSource != null) "_refSource" to refSource!!
            else "__mms_commitSource" to commitSource!!,
        )
    }
}

/**
 *   Used by BranchWrite and LockWrite
 *   Get back the transaction added in createRefCreatingTransaction - if transaction doesn't exist, check conditions
 *   validateTransaction will throw ServerBugException if no transaction is returned but all conditions pass -
 *     the only way this can happen is if there's another transaction that prevented the create function from inserting
 *     a transaction in the first place
 */
suspend fun AnyLayer1Context.validateRefCreatingTransaction(conditions: ConditionsGroup): KModel {
    val query = buildSparqlQuery {
        construct {
            txn()
        }
        where {
            txnOrInspections(null, conditions) {}
        }
    }
    val result = executeSparqlConstructOrDescribe(query) {
        prefixes(prefixes)
        // replace IRI substitution variables
        iri(
            // user specified either ref or commit
            if (refSource != null) "_refSource" to refSource!!
            else "__mms_commitSource" to commitSource!!,
        )
    }
    try {
        return validateTransaction(result, conditions)
    } catch (ex: ServerBugException) {
        // the conditions passed but there's no transaction, means some other transaction is in progress
        // throw 409
        throw HttpException("Another transaction is in progress", HttpStatusCode.Conflict)
    }
}

/**
 *   Delete transaction for model commit/model load - mt:diff is optional since it only happens for model load and may
 *   not have started yet in model load
 */
suspend fun AnyLayer1Context.deleteTransaction(): String {
    return executeSparqlUpdate("""
        with m-graph:Transactions
        delete {
            mt: ?p ?o .
            mt:diff ?diff_p ?diff_o .
        } where {           
            mt: ?p ?o .
            optional {
                mt:diff ?diff_p ?diff_o .
            }
        }
    """)
}

/**
 *   Used by ModelCommit and ModelLoad to do the finishing step of the transaction
 *   - update branch metadata to point to new commit
 *   - insert new commit data
 *   - for model load additional params are passed to replace staging graph with newly loaded graph
 */
fun AnyLayer1Context.genCommitUpdate(delete: String="", insert: String="", where: String=""): String {
    // generate sparql update
    return buildSparqlUpdate {
        delete {
            raw("""
                graph mor-graph:Metadata {
                    morb:
                        # replace branch pointer and etag
                        mms:commit ?baseCommit ;
                        mms:etag ?branchEtag .
                }
                $delete
            """)
        }
        insert {
            raw("""
                graph m-graph:Transactions {
                    mt: mms-txn:success true .
                }
            """.trimIndent())

            if(insert.isNotEmpty()) raw(insert)

            graph("mor-graph:Metadata") {
                raw("""
                    # new commit
                    morc: a mms:Commit ;
                        mms:parent ?baseCommit ;
                        mms:message ?_commitMessage ;
                        mms:submitted ?_now ;
                        mms:data morc-data: ;
                        mms:createdBy mu: ;
                        mms:id ?_txnId ;
                        mms:etag ?_txnId .
                    # commit data
                    morc-data: a mms:Update ;
                        mms:patch ?_patchString ;
                        mms:insGraph ?_insGraph ;
                        mms:delGraph ?_delGraph .
                    # update branch pointer and etag
                    morb: mms:commit morc: ;
                          mms:etag ?_txnId .
                """)
            }
        }
        where {
            raw("""
                graph mor-graph:Metadata {
                    morb: mms:etag ?branchEtag ;
                         mms:commit ?baseCommit .
                }
            """)

            raw("""
                $where
            """)
        }
    }
}

/**
 *   Used by ModelLoad to get difference between current staging graph and newly loaded graph in the form of delete/insert graphs
 */
fun AnyLayer1Context.genDiffUpdate(diffTriples: String="", conditions: ConditionsGroup?=null, rawWhere: String?=null, explicitDiffIri: String?=null): String {
    return buildSparqlUpdate {
        insert {
            subtxn("diff", mapOf(
                "mms-txn:srcGraph" to "?srcGraph",
                "mms-txn:dstGraph" to "?dstGraph",
                "mms-txn:insGraph" to "?insGraph",
                "mms-txn:delGraph" to "?delGraph",
            )) {
                autoPolicy(Scope.DIFF, Role.ADMIN_DIFF)
            }

            raw("""
                graph ?insGraph {
                    ?ins_s ?ins_p ?ins_o .
                }

                graph ?delGraph {
                    ?del_s ?del_p ?del_o .
                }

                graph mor-graph:Metadata {
                    ?diff a mms:Diff ;
                        mms:id ?diffId ;
                        mms:etag ?diffId ;
                        mms:createdBy mu: ;
                        mms:srcCommit ?srcCommit ;
                        mms:dstCommit ?dstCommit ;
                        mms:insGraph ?insGraph ;
                        mms:delGraph ?delGraph .

                    $diffTriples
                }
            """)
        }
        where {
            raw("""
                ${conditions?.requiredPatterns()?.joinToString("\n") ?: ""}

                ${rawWhere?: ""}

                bind(
                    sha256(
                        concat(str(?dstCommit), "\n", str(?srcCommit))
                    ) as ?diffId
                )

                ${if(explicitDiffIri != null) """
                    bind(<$explicitDiffIri> as ?diff)
                """ else """
                    bind(
                        iri(
                            concat(str(?dstCommit), "/diffs/", ?diffId)
                        ) as ?diff
                    )
                """}

                bind(
                    iri(
                        concat(str(mor-graph:), "Diff.Ins.", ?diffId)
                    ) as ?insGraph
                )
                
                bind(
                    iri(
                        concat(str(mor-graph:), "Diff.Del.", ?diffId)
                    ) as ?delGraph
                )


                {
                    # delete every triple from the source graph...
                    graph ?srcGraph {
                        ?del_s ?del_p ?del_o .
                    }
                    
                    # ... that isn't in the destination graph 
                    filter not exists {
                        graph ?dstGraph {
                            ?del_s ?del_p ?del_o .
                        }
                    }
                } union {
                    # insert every triple from the destination graph...
                    graph ?dstGraph {
                        ?ins_s ?ins_p ?ins_o .
                    }
                    
                    # ... that isn't in the source graph
                    filter not exists {
                        graph ?srcGraph {
                            ?ins_s ?ins_p ?ins_o .
                        }
                    }
                } union {}
            """)
        }
    }
}
suspend fun AnyLayer1Context.diffAndFinalizeCommit(dstGraphIri: String, srcGraphIri: String, srcCommitIri: String, localConditions: ConditionsGroup, commitUpdateString: String): String {
    // compute the delta
    val updateString = genDiffUpdate()
    executeSparqlUpdate(updateString) {
        prefixes(prefixes)
        iri(
            // use current branch as ref source
            "srcRef" to prefixes["morb"]!!,
            // set dst graph
            "dstGraph" to dstGraphIri,
            // set dst commit (this commit)
            "dstCommit" to prefixes["morc"]!!,
            // use explicit srcGraph
            "srcGraph" to srcGraphIri,
            // use explicit srcCommit
            "srcCommit" to srcCommitIri,
        )
    }
    // validate diff creation
    lateinit var diffConstructResponseText: String
    val diffConstructModel = run {
        val diffConstructString = buildSparqlQuery {
            construct {
                txn("diff")
                etag("morb:")
            }
            where {
                group {
                    txn("diff", true)
                    etag("morb:")
                }
            }
        }
        diffConstructResponseText = executeSparqlConstructOrDescribe(diffConstructString)
        log("Diff construct response:\n$diffConstructResponseText")

        validateTransaction(diffConstructResponseText, localConditions, "diff")
    }

    // shortcut lambda for fetching properties in returned model
    val propertyUriAt = { res: Resource, prop: Property ->
        diffConstructModel.listObjectsOfProperty(res, prop).let {
            if (it.hasNext()) it.next().asResource().uri else null
        }
    }

    // locate transaction node
    val transactionNode = diffConstructModel.createResource(prefixes["mt"] + "diff")

    // get ins/del graphs
    val diffInsGraph = propertyUriAt(transactionNode, MMS.TXN.insGraph)
    val diffDelGraph = propertyUriAt(transactionNode, MMS.TXN.delGraph)

    //for some reason, on fuseki, even if the construct is empty, it still returns prefixes...
    val deleteDataResponseText = executeSparqlConstructOrDescribe("""
        construct {
            ?del_s ?del_p ?del_o .
        }
        where {                    
            graph ?_delGraph {
                ?del_s ?del_p ?del_o .
            }
        }
    """) {
        iri(
            "_delGraph" to diffDelGraph!!,
        )
    }

    val insertDataResponseText = executeSparqlConstructOrDescribe("""
        construct {
            ?ins_s ?ins_p ?ins_o .
        }
        where {                    
            graph ?_insGraph {
                ?ins_s ?ins_p ?ins_o .
            }
        }
    """) {
        iri(
            "_insGraph" to diffInsGraph!!,
        )
    }
    val insertModel = parseModelStripPrefixes(RdfContentTypes.Turtle, insertDataResponseText)
    val deleteModel = parseModelStripPrefixes(RdfContentTypes.Turtle, deleteDataResponseText)
    // empty delta (no changes)
    if (insertModel.isEmpty && deleteModel.isEmpty) {
        // remove the diff metadata and auto-created policy inserted by the diff update above;
        // the commit this diff describes will never be created, so leaving them would accrete a
        // dangling mms:Diff and an orphaned policy on every no-op update
        executeSparqlUpdate("""
            delete {
                graph mor-graph:Metadata {
                    ?diff ?diff_p ?diff_o .
                }
                graph m-graph:AccessControl.Policies {
                    ?createdPolicy ?createdPolicy_p ?createdPolicy_o .
                }
                graph m-graph:Transactions {
                    mt: mms:createdPolicy ?createdPolicy .
                }
            }
            where {
                graph mor-graph:Metadata {
                    ?diff a mms:Diff ;
                        mms:dstCommit morc: ;
                        ?diff_p ?diff_o .
                }
                optional {
                    graph m-graph:Transactions {
                        mt: mms:createdPolicy ?createdPolicy .
                    }
                    graph m-graph:AccessControl.Policies {
                        ?createdPolicy ?createdPolicy_p ?createdPolicy_o .
                    }
                }
            }
        """) {
            prefixes(prefixes)
        }

        // nothing was committed: respond with the commit the branch still points to
        val unchangedCommitResponseText = executeSparqlConstructOrDescribe("""
            construct {
                ?_commit ?commit_p ?commit_o .
            }
            where {
                graph mor-graph:Metadata {
                    ?_commit ?commit_p ?commit_o .
                }
            }
        """) {
            prefixes(prefixes)
            iri(
                "_commit" to srcCommitIri,
            )
        }
        val unchangedCommitModel = parseModelStripPrefixes(RdfContentTypes.Turtle, unchangedCommitResponseText)
        val unchangedCommitEtag = unchangedCommitModel.createResource(srcCommitIri).getProperty(MMS.etag)
            ?.`object`?.asLiteral()?.string
            ?: srcCommitIri.trimEnd('/').substringAfterLast('/')
        // set etag header to that of the unchanged commit
        call.response.header(HttpHeaders.ETag, unchangedCommitEtag)
        // provide location of the unchanged commit
        call.response.header(HttpHeaders.Location, srcCommitIri)
        // sanity check
        log("Sending unchanged commit response text to client: \n$unchangedCommitResponseText\n")
        // respond
        call.respondText(unchangedCommitResponseText, RdfContentTypes.Turtle)
        return ""
    }

    //create patch string to get from previous commit to loaded graph
    // ?__mms_model will be replaced with graph to apply to during branch/lock graph materialization
    var patchString = """
        delete {
            graph ?__mms_model {
                ?s ?p ?o .
            }
        } where {
            graph <$diffDelGraph> {
                ?s ?p ?o .
            }
        };
        insert {
            graph ?__mms_model {
                ?s ?p ?o .
            }
        } where {
            graph <$diffInsGraph> {
                ?s ?p ?o .
            }
        } 
    """.trimIndent()

    // snapshot creation: copy the new model state to a dedicated graph and register the
    // lock/snapshot metadata for the commit being created
    val snapshotUpdateString = """
        copy graph <$dstGraphIri> to graph mor-graph:Model.$transactionId ;

        insert data {
            graph m-graph:Graphs {
                mor-graph:Model.$transactionId a mms:ModelGraph .
            }

            graph mor-graph:Metadata {
                mor-lock:Commit.$transactionId a mms:Lock ;
                    mms:snapshot mor-snapshot:Model.$transactionId ;
                    mms:commit morc: .
                mor-snapshot:Model.$transactionId a mms:Model ;
                    mms:graph mor-graph:Model.$transactionId .
            }
        }
    """.trimIndent()

    val commitParams: SparqlParameterizer.() -> SparqlParameterizer = {
        prefixes(prefixes)

        iri(
            "_insGraph" to diffInsGraph!!,
            "_delGraph" to diffDelGraph!!,
        )

        datatyped(
            "_patchString" to (patchString to MMS_DATATYPE.sparql),
        )

        literal(
            "_txnId" to transactionId,
        )
    }

    log("Prepared commit update string:")
    if(useAtomicCommit()) {
        // the store executes multi-operation updates transactionally: send the snapshot
        // creation and branch-pointer move as one atomic request (snapshot ops still first so
        // behavior degrades to write-ahead if the store's transactionality was misdetected)
        executeSparqlUpdate("$snapshotUpdateString ;\n\n$commitUpdateString", commitParams)
    }
    else {
        // write-ahead ordering: create the snapshot and its metadata BEFORE moving the branch
        // pointer. a failure between the two requests then leaves only reclaimable orphans
        // (a snapshot/lock for a commit that never landed) instead of a branch whose current
        // commit has no snapshot — a state every subsequent commit rejects as corrupt
        executeSparqlUpdate(snapshotUpdateString) {
            prefixes(prefixes)
        }
        executeSparqlUpdate(commitUpdateString, commitParams)
    }

    val constructCommitString = buildSparqlQuery {
        construct {
            raw("""
                morc: ?commit_p ?commit_o .
            """)
        }
        where {
            raw("""
                graph mor-graph:Metadata {
                   morc: ?commit_p ?commit_o .
                }
            """)
        }
    }
    val constructCommitResponseText = executeSparqlConstructOrDescribe(constructCommitString)
    return constructCommitResponseText
}

// caches the result of the atomic multi-operation update support probe per application instance
private val ATOMIC_UPDATE_SUPPORTED = AttributeKey<Boolean>("flexo-mms.atomicUpdateSupported")

/**
 * Resolves whether commit finalization should send its two updates as a single request, per the
 * `atomic-commit` configuration ("always"/"never"/"auto"). In auto mode the quad-store is probed
 * once per application instance and the result cached; anything inconclusive falls back to the
 * sequential write-ahead path, which is safe on any SPARQL 1.1 store.
 */
suspend fun AnyLayer1Context.useAtomicCommit(): Boolean {
    val application = call.application
    return when(application.atomicCommitMode) {
        "always" -> true
        "never" -> false
        else -> {
            if(!application.attributes.contains(ATOMIC_UPDATE_SUPPORTED)) {
                application.attributes.put(ATOMIC_UPDATE_SUPPORTED, probeAtomicUpdateSupport())
            }
            application.attributes[ATOMIC_UPDATE_SUPPORTED]
        }
    }
}

/**
 * Probes whether the quad-store executes multi-operation SPARQL update requests as a single
 * transaction. Sends a request whose first operation inserts a marker and whose second operation
 * fails (COPY of a graph that does not exist, without SILENT): if the request errors and the
 * marker was rolled back, the store is transactional. A request that succeeds outright (store is
 * lenient about the failing operation) is treated as inconclusive.
 */
suspend fun AnyLayer1Context.probeAtomicUpdateSupport(): Boolean {
    val markerGraph = "urn:mms:atomic-probe:$transactionId"
    var supported = false

    try {
        executeSparqlUpdate("""
            insert data {
                graph <$markerGraph> {
                    <urn:mms:probe> <urn:mms:probe> <urn:mms:probe> .
                }
            } ;
            copy graph <urn:mms:atomic-probe-missing:$transactionId> to graph <urn:mms:atomic-probe-dst:$transactionId>
        """.trimIndent())

        // the failing operation was tolerated; inconclusive — use the sequential path
        supported = false
    }
    catch(e: Non200Response) {
        // request failed as intended; transactional stores roll back the marker insert
        val askResponse = executeSparqlSelectOrAsk("""
            ask {
                graph <$markerGraph> {
                    ?s ?p ?o .
                }
            }
        """.trimIndent())
        supported = !parseSparqlResultsJsonAsk(askResponse)
    }
    finally {
        try {
            executeSparqlUpdate("drop silent graph <$markerGraph>")
        }
        catch(e: Exception) {
            log.warn("Failed to clean up atomic-update probe graph <$markerGraph>: ${e.message}")
        }
    }

    log.info("Atomic multi-operation update support: $supported")
    return supported
}

/**
 *   Best-effort cleanup of auto-created commit locks from a previous commit.
 *   Finds locks whose IRI matches the mor-lock:Commit.* pattern and that reference the given base commit,
 *   then deletes lock/snapshot metadata and drops the model graph if no longer referenced.
 */
suspend fun AnyLayer1Context.cleanupPreviousCommitLock(baseCommitIri: String) {
    // Find auto-created commit locks for the previous commit that are safe to clean up
    val findLocksQuery = """
        select ?prevLock ?snapshot ?modelGraph where {
            graph mor-graph:Metadata {
                ?prevLock a mms:Lock ;
                    mms:commit <$baseCommitIri> .
                filter(strstarts(str(?prevLock), concat(str(mor-lock:), "Commit.")))

                optional {
                    ?prevLock mms:snapshot ?snapshot .
                    ?snapshot mms:graph ?modelGraph .
                }
            }

            # exclude user-created locks (they have mms:etag; auto-created commit locks do not)
            filter not exists {
                graph mor-graph:Metadata {
                    ?prevLock mms:etag ?_etag .
                }
            }

            filter not exists {
                graph m-graph:Cluster {
                    ?_collection a mms:Collection ;
                        mms:collects ?prevLock .
                }
            }

            # skip if any branch still points to this commit (lock is needed for model materialization)
            filter not exists {
                graph mor-graph:Metadata {
                    ?_anyBranch a mms:Branch ;
                        mms:commit <$baseCommitIri> .
                }
            }

            # skip if this is the root commit (created by repo create, has no real parent)
            filter not exists {
                graph mor-graph:Metadata {
                    <$baseCommitIri> mms:parent rdf:nil .
                }
            }
        }
    """

    val results = executeSparqlSelectOrAsk(findLocksQuery) {
        prefixes(prefixes)
    }
    val bindings = parseSparqlResultsJsonSelect(results)

    if (bindings.isEmpty()) return

    for (binding in bindings) {
        val prevLockIri = binding["prevLock"]?.jsonObject?.get("value")?.jsonPrimitive?.content ?: continue
        val modelGraphIri = binding["modelGraph"]?.jsonObject?.get("value")?.jsonPrimitive?.content

        // Delete lock metadata and snapshot metadata (snapshot only if no other lock references it)
        executeSparqlUpdate("""
            delete {
                graph mor-graph:Metadata {
                    <$prevLockIri> ?lock_p ?lock_o .
                }
                graph mor-graph:Metadata {
                    ?snapshot ?snapshot_p ?snapshot_o .
                }
            }
            where {
                graph mor-graph:Metadata {
                    <$prevLockIri> ?lock_p ?lock_o .

                    optional {
                        <$prevLockIri> mms:snapshot ?snapshot .
                        ?snapshot ?snapshot_p ?snapshot_o .

                        filter not exists {
                            ?otherLock mms:snapshot ?snapshot .
                            filter(?otherLock != <$prevLockIri>)
                        }
                    }
                }
            }
        """) {
            prefixes(prefixes)
        }

        // Drop the model graph if no other snapshot still references it
        if (modelGraphIri != null) {
            val stillReferenced = parseSparqlResultsJsonAsk(
                executeSparqlSelectOrAsk("""
                    ask where {
                        graph mor-graph:Metadata {
                            ?snapshot mms:graph <$modelGraphIri> .
                        }
                    }
                """) { prefixes(prefixes) }
            )
            if (!stillReferenced) {
                executeSparqlUpdate("drop silent graph <$modelGraphIri>")
                executeSparqlUpdate("""
                    delete data {
                        graph m-graph:Graphs {
                            <$modelGraphIri> a mms:ModelGraph .
                        }
                    }
                """) { prefixes(prefixes) }
            }
        }
    }
}

fun parseModelStripPrefixes(contentType: ContentType, body: String): KModel {
    return KModel().apply {
        parseRdfByContentType(contentType, body, this)
        // clear the prefix map so that stringified version uses full IRIs
        clearNsPrefixMap()
    }
}

val COMPRESSION_TIME_BUDGET = 3 * 1000L  // algorithm is allowed up to 3 seconds max to further optimize compression
val COMPRESSION_NO_RETRY_THRESHOLD = 12 * 1024 * 1024  // do not attempt to retry if compressed output is >12 MiB
// val COMPRESSION_MIN_REDUCTION = 0.05  // each successful trail must improve compression by at least 5%

val COMPRESSION_BLOCK_SIZES = listOf(
    1536 * 1024,
    1280 * 1024,
    1792 * 1024,
    1024 * 1024,
    2048 * 1024,
    2304 * 1024,
)

fun compressStringLiteral(string: String): String? {
    // acquire bytes
    val inputBytes = string.toByteArray()

    // don't compress below 1 KiB
    if(inputBytes.size < 1024) return null

    // prep best result from compression trials
    var bestResult = ByteArray(0)
    var bestResultSize = Int.MAX_VALUE

    // initial block size
    var blockSizeIndex = 0
    var blockSize = COMPRESSION_BLOCK_SIZES[blockSizeIndex]

    // start timing
    val start = System.currentTimeMillis()

    do {
        // prep output stream
        val stream = ByteArrayOutputStream()

        // instantiate compressor
        val migz = MiGzOutputStream(stream, Runtime.getRuntime().availableProcessors(), blockSize)

        // write input data and compress
        migz.write(inputBytes)

        // acquire bytes
        val outputBytes = stream.toByteArray()

        // stop timing
        val duration = System.currentTimeMillis() - start

        // better than best result
        if(outputBytes.size < bestResultSize) {
            // replace best result
            bestResult = outputBytes
            bestResultSize = outputBytes.size

            // size exceeds retry threshold or reduction is only marginally better
            if(bestResultSize > COMPRESSION_NO_RETRY_THRESHOLD) break
        }

        // time budget exceeded
        if(duration > COMPRESSION_TIME_BUDGET) break

        // tested every block size
        if(++blockSizeIndex >= COMPRESSION_BLOCK_SIZES.size) break

        // adjust block size for next iteration
        blockSize = COMPRESSION_BLOCK_SIZES[blockSizeIndex]
    } while(true)

    return String(bestResult)
}
