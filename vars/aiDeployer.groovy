// Runs a deploy closure. If it fails: collect diagnostics, ask Ollama AND Gemini
// the same question through the LLM gateway (llmSuggest), print both answers and a comparison, then
// pause on an input step:
//   Accept -> run the chosen suggestion's commands (or your own), then retry
//   Abort  -> Reject: the build fails
// Nothing a model suggests is ever run without that human Accept.

import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException

def call(Map cfg = [:], Closure deployBody) {
    String ns       = cfg.namespace ?: env.NAMESPACE
    String release  = cfg.release ?: 'release'
    String logFile  = cfg.logFile ?: 'helm-deploy.log'
    int maxAttempts = (cfg.maxAttempts ?: 2) as int
    int approvalMin = (cfg.approvalTimeoutMinutes ?: 30) as int

    for (int attempt = 1; attempt <= maxAttempts; attempt++) {
        try {
            deployBody()
            echo "Deployment of '${release}' succeeded on attempt ${attempt}."
            return
        } catch (FlowInterruptedException e) {
            throw e   // build was aborted by a person: don't ask the AI
        } catch (err) {
            echo "Deployment attempt ${attempt}/${maxAttempts} failed: ${err}"

            String diag = llmSuggest.collectDiagnostics(namespace: ns, release: release, logFile: logFile,
                                                         valuesFile: cfg.valuesFile ?: 'values.yaml')
            Map r = llmSuggest(
                namespace  : ns,
                release    : release,
                diagnostics: diag,
                error      : err.toString(),
                gatewayUrl : cfg.gatewayUrl,
                gatewayCredentialsId: cfg.gatewayCredentialsId ?: 'llm_gateway_key',
                ollamaAlias: cfg.containsKey('ollamaAlias') ? cfg.ollamaAlias : 'ollama-qwen',
                geminiAlias: cfg.containsKey('geminiAlias') ? cfg.geminiAlias : 'gemini-flash',
                responseFormat: cfg.responseFormat ?: 'json_schema'
            )
            Map o = r.ollama
            Map g = r.gemini
            llmSuggest.printComparison(r)
            archiveArtifacts allowEmptyArchive: true,
                             artifacts: ".llm/*.json, .llm/diagnostics.txt, ${logFile}"
            currentBuild.description = "Ollama: ${o.root_cause} | Gemini: ${g.root_cause}".take(400)

            if (attempt == maxAttempts) {
                error "Deployment failed after ${maxAttempts} attempt(s). See the Ollama and Gemini suggestions above."
            }

            // ---- Accept / Reject ----
            Map answer
            try {
                timeout(time: approvalMin, unit: 'MINUTES') {
                    answer = input(
                        id: "AiFix${attempt}",
                        message: "Deploy of '${release}' failed.\n" +
                                 "Ollama: ${o.root_cause}\n" +
                                 "Gemini: ${g.root_cause}\n" +
                                 "Accept = run the chosen commands, then retry the deploy. Abort = Reject and fail the build.",
                        ok: 'Accept',
                        parameters: [
                            choice(name: 'USE_SUGGESTION',
                                   choices: ['Ollama', 'Gemini', 'Custom (commands below)', 'None (just retry)'],
                                   description: "Ollama commands: ${summary(o.fix_commands)}\n" +
                                                "Gemini commands: ${summary(g.fix_commands)}"),
                            text(name: 'CUSTOM_COMMANDS',
                                 defaultValue: combinedTemplate(o, g),
                                 description: 'Used only with "Custom". One kubectl/helm command per line; lines starting with # are ignored.')
                        ]
                    )
                }
            } catch (FlowInterruptedException rejected) {
                currentBuild.result = 'FAILURE'
                error "AI suggestions rejected (or approval timed out after ${approvalMin} min). Failing the build."
            }

            String pick = answer.USE_SUGGESTION
            String chosen = ''
            if (pick == 'Ollama')      { chosen = o.fix_commands.join('\n') }
            else if (pick == 'Gemini') { chosen = g.fix_commands.join('\n') }
            else if (pick.startsWith('Custom')) { chosen = answer.CUSTOM_COMMANDS ?: '' }
            echo "Accepted: ${pick}"
            currentBuild.description = "${currentBuild.description} | accepted: ${pick}".take(500)

            List cmds = validateCommands(chosen)
            if (cmds) {
                echo "Running ${cmds.size()} reviewed command(s) before retrying."
                for (int i = 0; i < cmds.size(); i++) {
                    sh cmds[i]
                }
            } else {
                echo 'No commands to run. Retrying the deploy as-is (if the fix is a values.yaml change, Reject and edit values.yaml instead).'
            }
        }
    }
}

String summary(List cmds) {
    return cmds ? cmds.join(' ; ') : '(none, see values.yaml changes)'
}

/** Pre-fill for the Custom box: both suggestions, commented by source. */
String combinedTemplate(Map o, Map g) {
    List lines = ['# Ollama suggestion (uncomment to use):']
    for (int i = 0; i < o.fix_commands.size(); i++) { lines << "# ${o.fix_commands[i]}" }
    lines << '# Gemini suggestion (uncomment to use):'
    for (int i = 0; i < g.fix_commands.size(); i++) { lines << "# ${g.fix_commands[i]}" }
    return lines.join('\n')
}

/**
 * Defence in depth on top of human review: only plain kubectl/helm commands,
 * no shell operators, nothing that wipes namespaces or storage.
 */
List validateCommands(String text) {
    List out = []
    def lines = text.readLines()
    for (int i = 0; i < lines.size(); i++) {
        String line = lines[i].trim()
        if (!line || line.startsWith('#')) { continue }
        if (!(line ==~ /^(kubectl|helm)\s+[^;&|`$<>\\]+$/)) {
            error "Refusing to run '${line}': only plain kubectl/helm commands without shell operators are allowed."
        }
        if (line =~ /\bdelete\s+(ns|namespaces?|pv|pvc|persistentvolumes?|persistentvolumeclaims?|crds?|customresourcedefinitions?)\b/ ||
            line =~ /--all-namespaces|\s-A(\s|$)/) {
            error "Refusing to run '${line}': destructive or cluster-wide command."
        }
        if (line =~ /(?i)\b(create|apply|patch|edit|replace|delete|label|annotate)\s+(storageclass(es)?|sc|clusterroles?|clusterrolebindings?|roles?|rolebindings?|serviceaccounts?|sa|nodes?|no|namespaces?|ns|pv|persistentvolumes?|crds?|customresourcedefinitions?)\b/ ||
            line =~ /(?i)^kubectl\s+(auth\s+reconcile|certificate)\b/) {
            error "Refusing to run '${line}': changes RBAC or a cluster-scoped resource. Do that by hand, outside the pipeline."
        }
        if (line =~ /(?i)\byour[-_]|\bREPLACE|\bexample\b|\bplaceholder\b|\bxxx\b|\bchangeme\b/) {
            error "Refusing to run '${line}': it contains placeholder text. Edit it to real values first."
        }
        out << line
    }
    return out
}
