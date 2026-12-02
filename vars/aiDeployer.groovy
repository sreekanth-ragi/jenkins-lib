// Runs a deploy closure. If it fails: collect diagnostics, ask Ollama, print the
// suggestion, then pause on an input step:
//   Accept -> run the (reviewed, editable) kubectl/helm commands, then retry the deploy
//   Abort  -> Reject: the build fails
// Nothing the model suggests is ever run without that human Accept.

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

            String diag = ollamaSuggest.collectDiagnostics(namespace: ns, release: release, logFile: logFile)
            Map s = ollamaSuggest(
                ollamaUrl  : cfg.ollamaUrl,
                model      : cfg.model,
                namespace  : ns,
                release    : release,
                diagnostics: diag,
                error      : err.toString()
            )
            ollamaSuggest.printSuggestion(s)
            archiveArtifacts allowEmptyArchive: true, artifacts: ".ollama/*, ${logFile}"
            currentBuild.description = "AI: ${s.root_cause}".take(250)

            if (attempt == maxAttempts) {
                error "Deployment failed after ${maxAttempts} attempt(s). AI root cause: ${s.root_cause}"
            }

            // ---- Accept / Reject ----
            String reviewed
            try {
                timeout(time: approvalMin, unit: 'MINUTES') {
                    reviewed = input(
                        id: "AiFix${attempt}",
                        message: "Deploy of '${release}' failed. AI root cause: ${s.root_cause}\n" +
                                 "Accept = run the commands below, then retry the deploy.\n" +
                                 "Abort = Reject the suggestion and fail the build.",
                        ok: 'Accept',
                        parameters: [
                            text(name: 'FIX_COMMANDS',
                                 defaultValue: s.fix_commands.join('\n'),
                                 description: 'Review or edit before accepting. One kubectl/helm command per line. ' +
                                              'Clear it to retry without running anything.')
                        ]
                    )
                }
            } catch (FlowInterruptedException rejected) {
                currentBuild.result = 'FAILURE'
                error "AI suggestion rejected (or approval timed out after ${approvalMin} min). Failing the build."
            }

            List cmds = validateCommands(reviewed ?: '')
            if (cmds) {
                echo "Accepted. Running ${cmds.size()} reviewed command(s) before retrying."
                for (int i = 0; i < cmds.size(); i++) {
                    sh cmds[i]
                }
            } else {
                echo 'Accepted with no commands. Retrying the deploy as-is.'
            }
        }
    }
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
        if (line =~ /(?i)\b(create|apply|patch|edit|replace|delete|label|annotate)\s+(storageclass(es)?|sc|clusterroles?|clusterrolebindings?|nodes?|no|namespaces?|ns|pv|persistentvolumes?|crds?|customresourcedefinitions?)\b/) {
            error "Refusing to run '${line}': changes a cluster-scoped resource. Fix values.yaml instead."
        }
        if (line =~ /(?i)\byour[-_]|\bREPLACE|\bexample\b|\bplaceholder\b|\bxxx\b|\bchangeme\b/) {
            error "Refusing to run '${line}': it contains placeholder text. Edit it to real values first."
        }
        out << line
    }
    return out
}