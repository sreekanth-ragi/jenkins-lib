// Collects failure context from the cluster, sends it to Ollama and returns a
// structured suggestion. It never runs anything the model says: that is left to
// aiAssistedDeploy, after a human accepts.
//
// Requires: curl, kubectl and helm in the build container. No extra plugins:
// JSON is parsed with JsonSlurperClassic (fine in a trusted global library).
//
// All files under .ollama/ are written by `sh` (i.e. inside the build container,
// as its user), never by writeFile/writeJSON. On Kubernetes pod agents those
// steps write as the jnlp container's user, which cannot write into a directory
// that `sh` created as root -> AccessDeniedException.

/**
 * Ask Ollama for a suggestion.
 *
 * cfg keys:
 *   ollamaUrl   (default http://ollama.jenkins.svc.cluster.local:11434)
 *   model       (default qwen2.5-coder:7b)
 *   namespace, release
 *   diagnostics (String, from collectDiagnostics)
 *   error       (String, the Jenkins error message)
 *   timeoutSec  (default 180)
 *   numCtx      (default 16384) Ollama context window; its default (2-4k tokens)
 *               silently cuts off long diagnostics.
 *
 * Returns a Map: root_cause, explanation, fix_commands (List<String>),
 * values_changes, retry_recommended, confidence, raw (model text).
 */
def call(Map cfg) {
    String ollamaUrl = (cfg.ollamaUrl ?: 'http://ollama.jenkins.svc.cluster.local:11434').replaceAll('/+$', '')
    String model     = cfg.model ?: 'qwen2.5-coder:7b'
    String ns        = cfg.namespace
    String release   = cfg.release
    int timeoutSec   = (cfg.timeoutSec ?: 180) as int
    int numCtx       = (cfg.numCtx ?: 16384) as int

    String prompt = """You are a senior SRE helping debug a failed Helm deployment run by Jenkins on Kubernetes.

Release: ${release}
Namespace: ${ns}
Jenkins error: ${cfg.error}

Diagnostics (helm output, helm status/history, pods, events, pod describe and logs,
PVCs, the cluster's existing StorageClasses and nodes, and the values.yaml used):
-----
${cfg.diagnostics}
-----

Respond ONLY with a JSON object of this exact shape:
{
  "root_cause": "one sentence",
  "explanation": "short explanation that cites the evidence above",
  "fix_commands": ["kubectl ...", "helm ..."],
  "values_changes": "changes needed in values.yaml or the chart, or empty string",
  "retry_recommended": true,
  "confidence": "low | medium | high"
}
Rules for fix_commands:
- Only kubectl or helm commands, one per item, non-interactive, always with -n ${ns}.
- No shell operators (; && || | > < backticks \$()).
- Never delete namespaces, PVs, PVCs or CRDs.
- If the real fix is a values.yaml or code change, leave fix_commands empty and describe it in values_changes.
- Never use placeholders such as your-provisioner, <name>, example or REPLACE_ME. Use only names that
  appear in the diagnostics. If you would need a value you cannot see, leave fix_commands empty and say
  what is missing in the explanation.

How to choose a fix:
- Prefer pointing the release at resources that ALREADY EXIST in the cluster over creating new ones.
  Example: if a PVC references a StorageClass that is missing, check the "storage classes" section and
  tell the user to set the chart's storageClass value (use the exact key path from the values.yaml
  section) to an existing class, preferring the one marked (default). Do not create a StorageClass.
- Do not put helm upgrade/install in fix_commands: the pipeline re-runs the deploy with values.yaml
  after the fix, so --set overrides would be lost. Put value changes in values_changes.
- Do not create or modify cluster-scoped resources (StorageClass, PersistentVolume, Namespace,
  ClusterRole, ClusterRoleBinding, CRD, Node).
- A wrong value in values.yaml is fixed in values_changes as the exact YAML to change, e.g.
  "primary.persistence.storageClass: rook-ceph-block".
"""

    def body = [
        model  : model,
        prompt : prompt,
        stream : false,
        format : 'json',
        options: [temperature: 0.2, num_ctx: numCtx]
    ]

    String reqJson = groovy.json.JsonOutput.toJson(body)

    // The request JSON is passed through an env var and written by sh, and the
    // response comes back on stdout, so the jnlp user never touches .ollama/.
    String respText
    withEnv(["OLLAMA_URL=${ollamaUrl}", "OLLAMA_TIMEOUT=${timeoutSec}", "OLLAMA_REQ=${reqJson}"]) {
        respText = sh(returnStdout: true, script: '''
            set +x
            mkdir -p .ollama
            printf '%s' "$OLLAMA_REQ" > .ollama/request.json
            rm -f .ollama/response.json
            if curl -sS --fail --max-time "$OLLAMA_TIMEOUT" \
                 -H 'Content-Type: application/json' \
                 --data @.ollama/request.json \
                 -o .ollama/response.json \
                 "$OLLAMA_URL/api/generate" 1>&2; then
              cat .ollama/response.json
            else
              echo "__OLLAMA_CURL_FAILED__ exit=$?"
            fi
        ''').trim()
    }

    if (!respText || respText.startsWith('__OLLAMA_CURL_FAILED__')) {
        return fallback("Could not reach Ollama at ${ollamaUrl} (${respText ?: 'empty response'}). Check the ollama Service/Endpoints and that model '${model}' is pulled.")
    }

    Map resp = parseJson(respText)
    if (resp == null) {
        return fallback("Ollama returned something that is not JSON: ${respText.take(300)}")
    }
    String text = (resp.response ?: '').toString()

    try {
        Map s = parseJson(text)
        if (s == null) { throw new IllegalArgumentException('not a JSON object') }
        List cmds = []
        if (s.fix_commands) {
            for (int i = 0; i < s.fix_commands.size(); i++) {
                String c = s.fix_commands[i]?.toString()?.trim()
                if (c) { cmds << c }
            }
        }
        return [
            root_cause       : (s.root_cause ?: 'n/a').toString(),
            explanation      : (s.explanation ?: '').toString(),
            fix_commands     : cmds,
            values_changes   : (s.values_changes ?: '').toString(),
            retry_recommended: s.retry_recommended == true,
            confidence       : (s.confidence ?: 'unknown').toString(),
            raw              : text
        ]
    } catch (e) {
        // Model did not return valid JSON: still show what it said.
        def f = fallback('Model reply was not valid JSON, showing it as-is.')
        f.explanation = text
        f.raw = text
        return f
    }
}

/**
 * Gather context from the cluster. Every command is allowed to fail.
 * cfg: namespace, release, logFile (helm output file), valuesFile (default values.yaml),
 *      maxChars (default 16000)
 */
def collectDiagnostics(Map cfg) {
    int maxChars = (cfg.maxChars ?: 16000) as int
    String out
    withEnv(["DIAG_NS=${cfg.namespace}", "DIAG_RELEASE=${cfg.release}", "DIAG_LOG=${cfg.logFile ?: 'helm-deploy.log'}", "DIAG_VALUES=${cfg.valuesFile ?: 'values.yaml'}"]) {
        out = sh(returnStdout: true, script: '''
            set +e +x
            mkdir -p .ollama
            {
            echo "=== helm output (last 80 lines) ==="
            tail -n 80 "$DIAG_LOG" 2>/dev/null || echo "(no helm log file)"
            echo; echo "=== helm status ==="
            helm status "$DIAG_RELEASE" -n "$DIAG_NS" 2>&1 | head -n 40
            echo; echo "=== helm history ==="
            helm history "$DIAG_RELEASE" -n "$DIAG_NS" --max 5 2>&1
            echo; echo "=== pods ==="
            kubectl get pods -n "$DIAG_NS" -o wide 2>&1
            echo; echo "=== recent events ==="
            kubectl get events -n "$DIAG_NS" --sort-by=.lastTimestamp 2>&1 | tail -n 40
            # Pods that are not Running/Completed, or not fully ready (max 3)
            for p in $(kubectl get pods -n "$DIAG_NS" --no-headers 2>/dev/null \
                        | awk '{split($2,a,"/"); if (($3!="Running" && $3!="Completed") || ($3=="Running" && a[1]!=a[2])) print $1}' \
                        | head -n 3); do
              echo; echo "=== describe pod $p (tail) ==="
              kubectl describe pod "$p" -n "$DIAG_NS" 2>&1 | tail -n 40
              echo; echo "=== logs $p ==="
              kubectl logs "$p" -n "$DIAG_NS" --all-containers --tail=50 2>&1
              echo; echo "=== previous logs $p ==="
              kubectl logs "$p" -n "$DIAG_NS" --all-containers --previous --tail=30 2>&1
            done
            # Kept near the end: if the text is truncated, the start is cut, not this.
            echo; echo "=== PVCs in namespace ==="
            kubectl get pvc -n "$DIAG_NS" 2>&1
            for c in $(kubectl get pvc -n "$DIAG_NS" --no-headers 2>/dev/null | awk '$2!="Bound" {print $1}' | head -n 3); do
              echo; echo "=== describe pvc $c (tail) ==="
              kubectl describe pvc "$c" -n "$DIAG_NS" 2>&1 | tail -n 20
            done
            echo; echo "=== storage classes that exist in the cluster ==="
            kubectl get storageclass 2>&1
            echo; echo "=== nodes ==="
            kubectl get nodes -o wide 2>&1
            echo; echo "=== $DIAG_VALUES used for this deploy (secrets redacted, first 150 lines) ==="
            sed -E 's/^([[:space:]]*[A-Za-z0-9_-]*([Pp]assword|[Ss]ecret|[Tt]oken|[Aa]pi[Kk]ey)[A-Za-z0-9_-]*:[[:space:]]*).+$/\\1<redacted>/' \
                "$DIAG_VALUES" 2>/dev/null | head -n 150 || echo "(no values file)"
            } 2>&1 | tee .ollama/diagnostics.txt
            true
        ''')
    }
    if (out.length() > maxChars) {
        out = '...(truncated)...\n' + out.substring(out.length() - maxChars)
    }
    return out
}

/** Print a suggestion to the console in a readable block. */
def printSuggestion(Map s) {
    String cmds = '    (none)'
    if (s.fix_commands) {
        List lines = []
        for (int i = 0; i < s.fix_commands.size(); i++) { lines << "    \$ ${s.fix_commands[i]}" }
        cmds = lines.join('\n')
    }
    echo """
================= AI DEPLOYMENT SUGGESTION (Ollama) =================
Root cause : ${s.root_cause}
Confidence : ${s.confidence}
Retry      : ${s.retry_recommended ? 'recommended' : 'not recommended'}

Explanation:
${s.explanation}

Suggested commands (NOT run until you accept):
${cmds}

values.yaml / chart changes:
${s.values_changes ?: '(none)'}
=====================================================================
"""
}

/**
 * Parse JSON into plain (serializable) HashMap/ArrayList. Returns null if the text
 * is not a JSON object. @NonCPS because the slurper is not CPS-serializable.
 */
@NonCPS
Map parseJson(String text) {
    try {
        def o = new groovy.json.JsonSlurperClassic().parseText(text ?: '')
        return (o instanceof Map) ? (Map) o : null
    } catch (Exception e) {
        return null
    }
}

Map fallback(String msg) {
    return [root_cause: msg, explanation: '', fix_commands: [], values_changes: '',
            retry_recommended: false, confidence: 'none', raw: '']
}