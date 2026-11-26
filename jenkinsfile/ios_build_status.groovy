import groovy.transform.Field
@Library('jenkins-ios-shared-lib') _

// This is global variable is required to check if the unit test step was reached or not. This is required to avoid running the parse_and_upload_build_warnings_and_errors lane if the unit test step was not reached.
@Field boolean runUnitTestsStepReached = false

// Loaded jenkinsfile/package_tests.groovy. The stage and its post block share it.
@Field def packageTests = null

// Loaded jenkinsfile/benchmarks.groovy. The stage and its post block share it.
@Field def benchmarks = null

// Loaded jenkinsfile/snapshot_tests.groovy. The stage and its post block share it.
@Field def snapshotTests = null

// Snapshot packages to test: null for every package. selectTests() sets it.
@Field List snapshotPackages = []

// The main app and the package tests run on two agents in parallel.
// The branch that ends last posts the reports that combine both. See finishTestBranch().
@Field int testBranchesExpected = 1
@Field int testBranchesDone = 0
@Field boolean mainAppFailed = false
@Field boolean packagesFailed = false

NODE_LABELS = 'mac-jenkins-slave-ios-xcode-26'

def postWarningAboutFilesChanged(int maxNumberOfFilesAllowed) {
    if (!runUnitTestsStepReached) {
        return
    }

    withCredentials([gitUsernamePassword(credentialsId: 'Gitlab-Access-Token', gitToolName: 'Default')]) {
        def script = "git diff --name-only origin/develop...origin/${env.BRANCH_NAME} -- \"*.swift\" | wc -l"
        def numberOfFiles = sh(script: script, returnStdout: true).trim() ?: "0"

        if (numberOfFiles.toInteger() <= maxNumberOfFilesAllowed) {
            return
        }

        def message = ":warning: Over 10 `.swift` files changed, please explain why you need to do this change or break the MR into smaller ones"
        statusNotifier.postMessage(message, env.MEGA_IOS_PROJECT_ID, "warning")
    }
}

def executeFastlaneTask(taskCommand, checkRunUnitTestsStep = true) {
    if (checkRunUnitTestsStep && !runUnitTestsStepReached) {
        return
    }

    withCredentials([usernamePassword(credentialsId: 'Gitlab-Access-Token', usernameVariable: 'USERNAME', passwordVariable: 'TOKEN')]) {
        script {
            envInjector.injectEnvs {
                def mr_number = commonUtils.getMRNumber()
                if (mr_number != null && !mr_number.isEmpty()) {
                    try {
                        sh "bundle exec fastlane ${taskCommand} mr:${mr_number} token:${TOKEN}"
                    } catch (Exception e) {
                        error("Fastlane task ${taskCommand} failed: ${e.message}")
                    }
                }
            }
        }
    }
}

def postBuildWarnings() {
    executeFastlaneTask("post_build_warnings")
}

def postCoverageReportToMR() {
    executeFastlaneTask("post_coverage_report_to_mr")
}

def postErrors() {
    executeFastlaneTask("post_errors", false)
}

// Writes outputs/errors.md for failed tests or build errors, and outputs/flaky_tests.md for flaky tests.
// A parser error is logged and never changes the build result.
def runErrorParsingKit(String arguments = '') {
    // No tests ran, so there is no xcresult to read.
    if (!fileExists('derivedData/Logs/Test')) {
        return
    }
    dir("scripts/ErrorParsingKit/") {
        def status = sh(script: "swift run ErrorParsingKit ${arguments}".trim(), returnStatus: true)
        if (status != 0) {
            echo "Warning: ErrorParsingKit failed with exit code ${status}"
        }
    }
}

// Writes outputs/warnings.md from the newest result bundle. A parser error is logged and never changes the build result.
def runWarningParsingKit() {
    if (!fileExists('derivedData/Logs/Test')) {
        return
    }
    dir("scripts/WarningParsingKit/") {
        def status = sh(script: 'swift run', returnStatus: true)
        if (status != 0) {
            echo "Warning: WarningParsingKit failed with exit code ${status}"
        }
    }
}

def postFlakyTests() {
    // Report only. Any problem here is logged and never changes the build result.
    try {
        def mainAppFlakyTests = fileExists('outputs/flaky_tests_main.md') ?
                                    readFile('outputs/flaky_tests_main.md') : ''
        def packagesFlakyTests = fileExists('outputs/flaky_tests_packages.md') ?
                                    readFile('outputs/flaky_tests_packages.md') : ''
        if (!mainAppFlakyTests && !packagesFlakyTests) {
            return
        }
        def separator = (mainAppFlakyTests && packagesFlakyTests) ? '\n\n' : ''

        writeFile file: 'outputs/flaky_tests.md',
                 text: "${mainAppFlakyTests}${separator}${packagesFlakyTests}"

        executeFastlaneTask("post_flaky_tests", false)
    } catch (InterruptedException e) {
        throw e
    } catch (Exception e) {
        echo "Flaky tests report failed: ${e}"
    }
}

// Unstashes report files that another agent stashed. A branch that failed early stashes nothing.
// The package stage stashes with artifactStasher, the main app stage with the plain stash step.
def unstashReports(String name, boolean fromArtifactStasher) {
    try {
        if (fromArtifactStasher) {
            artifactStasher.unstashArtifact(name)
        } else {
            unstash name
        }
    } catch (InterruptedException e) {
        throw e
    } catch (Exception e) {
        echo "No ${name} files: ${e}"
    }
}

// Renames the main app report files, so they keep their names in the workspace of the package tests.
def stashMainAppReports() {
    sh 'if [ -f outputs/errors.md ]; then mv outputs/errors.md outputs/errors_main.md; fi'
    sh 'if [ -f outputs/flaky_tests.md ]; then mv outputs/flaky_tests.md outputs/flaky_tests_main.md; fi'
    sh 'if [ -f fastlane/code_coverage.md ]; then mv fastlane/code_coverage.md fastlane/code_coverage_main.md; fi'
    stash name: 'main-app-reports', allowEmpty: true,
          includes: 'outputs/errors_main.md,outputs/flaky_tests_main.md,fastlane/code_coverage_main.md'
}

// Called in the cleanup block of each test branch, after the branch stashed its report files.
// The branch that ends last posts the combined reports. Pipeline code between two steps runs without a break,
// so the counter cannot change between the increment and the check.
def finishTestBranch() {
    testBranchesDone += 1
    if (testBranchesDone < testBranchesExpected) {
        echo "The other test branch posts the combined reports."
        return
    }
    // Report only. Any problem here is logged and never changes the build result.
    try {
        envInjector.injectEnvs {
            postCombinedTestReports()
        }
    } catch (InterruptedException e) {
        throw e
    } catch (Exception e) {
        echo "Combined test reports failed: ${e}"
    }
}

def postCombinedTestReports() {
    unstashReports('main-app-reports', false)
    unstashReports('swift-packages-errors', true)
    unstashReports('swift-packages-flaky-tests', true)
    unstashReports('swift-packages-coverage', true)

    if (mainAppFailed || packagesFailed || currentBuild.currentResult != 'SUCCESS') {
        statusNotifier.postFailure(":x: Build failed", env.MEGA_IOS_PROJECT_ID)
        def mainAppErrors = fileExists('outputs/errors_main.md') ? readFile('outputs/errors_main.md') : ''
        def packagesErrors = fileExists('outputs/errors_packages.md') ? readFile('outputs/errors_packages.md') : ''
        def separator = (packagesErrors && mainAppErrors) ? '\n\n' : ''
        writeFile file: 'outputs/errors.md', text: "${mainAppErrors}${separator}${packagesErrors}"
        postErrors()
    } else {
        def mainCoverage = fileExists('fastlane/code_coverage_main.md') ? readFile('fastlane/code_coverage_main.md') : ''
        def packagesCoverage = fileExists('fastlane/code_coverage_packages.md') ? readFile('fastlane/code_coverage_packages.md') : ''
        writeFile file: 'fastlane/code_coverage.md', text: "${mainCoverage}${packagesCoverage}"
        statusNotifier.postSuccess(":white_check_mark: Build status check succeeded", env.MEGA_IOS_PROJECT_ID)
        postCoverageReportToMR()
    }
    // A flaky test does not fail the build, so it is reported on success too.
    postFlakyTests()
}

def postAppSizeToMR() {
    executeFastlaneTask("post_app_size_to_mr")
}

def postBenchmarkReportToMR() {
    // The report matters most when the benchmarks fail, so it does not wait for the unit test step.
    executeFastlaneTask("post_benchmark_report_to_mr", false)
}

def postL10nLintReportToMR() {
    // Report only. Any problem here is logged and never changes the build result.
    try {
        withCredentials([gitUsernamePassword(credentialsId: 'Gitlab-Access-Token', gitToolName: 'Default')]) {
            sh "bundle install"
            def options = load('jenkinsfile/l10n_lint.groovy').runLocalizationCheck()
            if (options != null) {
                executeFastlaneTask("post_l10n_lint_report_to_mr ${options}".trim(), false)
            }
        }
    } catch (InterruptedException e) {
        throw e
    } catch (Exception e) {
        echo "Localization check failed: ${e}"
    }
}

// Decides every test selection once, before the package, snapshot and benchmark tests start.
// Keeps it in test_selection.json.
// The package selector falls back to the full suite on an error. A benchmark or snapshot selector error
// fails the main app build stage. A stage whose selection did not finish takes no agent.
def selectTests() {
    packageTests = load('jenkinsfile/package_tests.groovy')
    benchmarks = load('jenkinsfile/benchmarks.groovy')
    snapshotTests = load('jenkinsfile/snapshot_tests.groovy')

    packageTests.selection = packageTests.selectPackageTests()
    // Set before the other selectors run. If one of them throws, the package tests still run,
    // and the combined report must wait for them.
    testBranchesExpected = packageTests.selection.tests == 'NONE' ? 1 : 2
    benchmarks.packages = benchmarks.selectPackages()
    snapshotPackages = snapshotTests.selectPackages()

    def selection = [
        packageTests: packageTests.selection,
        benchmarkPackages: benchmarks.packages,
        snapshotPackages: snapshotPackages == null ? 'ALL' : snapshotPackages
    ]
    echo "Test selection: ${selection}"
    // The file is for reading only. A problem here must not stop the build.
    try {
        def json = groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(selection))
        writeFile file: 'test_selection.json', text: json
        archiveArtifacts artifacts: 'test_selection.json', allowEmptyArchive: true
    } catch (InterruptedException e) {
        throw e
    } catch (Exception e) {
        echo "Could not write test_selection.json: ${e}"
    }
}

def setupProjectDependencies() {
    sh "bundle install"
    sh "git submodule foreach --recursive git clean -xfd"
    sh "git submodule sync --recursive"
    sh "git submodule update --init --recursive"
    dir("Modules/DataSource/MEGAChatSDK/Sources/MEGAChatSDK/src/") {
        sh "cmake -P genDbSchema.cmake"
    }
    sh "bundle exec fastlane configure_sdk_and_chat_library use_cache:true"
}


// MARK: - Test stages that wait for the selection

// The main app stage sets it when the selection ends, or when the stage ends without a selection.
@Field boolean selectionDone = false

// Waits without an agent, so a waiting stage never holds an agent.
def waitForSelection() {
    waitUntil {
        selectionDone
    }
}

def cleanWorkspace() {
    cleanWs(
        cleanWhenFailure: true,
        cleanWhenAborted: true,
        cleanWhenNotBuilt: true,
        cleanWhenUnstable: true,
        cleanWhenSuccess: true,
        disableDeferredWipeout: true,
        deleteDirs: true
    )
}

// Report only. Any problem here is logged and never hides the error of the stage.
def runReportStep(String name, Closure body) {
    try {
        body()
    } catch (InterruptedException e) {
        throw e
    } catch (Exception e) {
        echo "${name} failed: ${e}"
    }
}

// Call it after waitForSelection().
def runPackageTestsStage() {
    if (packageTests == null || packageTests.selection.tests == 'NONE') {
        echo "No package test is selected. The stage takes no agent."
        return
    }
    node(NODE_LABELS) {
        withCredentials([string(credentialsId: 'MEGA_IOS_PROJECT_ID', variable: 'MEGA_IOS_PROJECT_ID')]) {
            Throwable failure = null
            try {
                checkout scm
                // Includes the setup and the package build of a new workspace.
                timeout(time: 45, unit: 'MINUTES') {
                    gitlabCommitStatus(name: 'Swift Packages - Run Unit test and generate code coverage') {
                        withCredentials([gitUsernamePassword(credentialsId: 'Gitlab-Access-Token', gitToolName: 'Default')]) {
                            envInjector.injectEnvs {
                                setupProjectDependencies()
                                packageTests.runPackageTests()
                            }
                        }
                    }
                }
            } catch (Throwable e) {
                failure = e
                packagesFailed = true
            }
            try {
                envInjector.injectEnvs {
                    runReportStep('Package error report') {
                        runErrorParsingKit()
                        if (fileExists('outputs/flaky_tests.md')) {
                            sh 'mv outputs/flaky_tests.md outputs/flaky_tests_packages.md'
                            artifactStasher.stashArtifact('swift-packages-flaky-tests', 'outputs/flaky_tests_packages.md')
                        }
                        if (failure != null && fileExists('outputs/errors.md')) {
                            sh 'mv outputs/errors.md outputs/errors_packages.md'
                            artifactStasher.stashArtifact('swift-packages-errors', 'outputs/errors_packages.md')
                        }
                    }
                    if (failure == null) {
                        runReportStep('Package coverage report') {
                            packageTests.reportPackageCoverage()
                        }
                    }
                }
                finishTestBranch()
            } finally {
                cleanWorkspace()
            }
            if (failure != null) {
                throw failure
            }
        }
    }
}

// Call it after waitForSelection().
def runSnapshotTestsStage() {
    if (snapshotTests == null || (snapshotPackages != null && snapshotPackages.isEmpty())) {
        echo "No snapshot package is selected. The stage takes no agent."
        return
    }
    node(NODE_LABELS) {
        try {
            checkout scm
            // Includes the submodule checkout of a new workspace.
            timeout(time: 30, unit: 'MINUTES') {
                gitlabCommitStatus(name: 'Snapshot tests') {
                    withCredentials([gitUsernamePassword(credentialsId: 'Gitlab-Access-Token', gitToolName: 'Default')]) {
                        envInjector.injectEnvs {
                            snapshotTests.runSnapshotTests(snapshotPackages)
                        }
                    }
                }
            }
        } finally {
            runReportStep('Snapshot archive') {
                snapshotTests.archiveSnapshotResults()
            }
            cleanWorkspace()
        }
    }
}

// Call it after waitForSelection().
def runBenchmarksStage() {
    if (benchmarks == null || benchmarks.packages.isEmpty()) {
        echo "No benchmark package is selected. The stage takes no agent."
        return
    }
    node(NODE_LABELS) {
        try {
            checkout scm
            // A change to the benchmark tooling runs every package. That takes about 30 min.
            timeout(time: 50, unit: 'MINUTES') {
                gitlabCommitStatus(name: 'Benchmarks') {
                    withCredentials([gitUsernamePassword(credentialsId: 'Gitlab-Access-Token', gitToolName: 'Default')]) {
                        envInjector.injectEnvs {
                            setupProjectDependencies()
                            benchmarks.runBenchmarks()
                        }
                    }
                }
            }
        } finally {
            runReportStep('Benchmark report') {
                envInjector.injectEnvs {
                    if (benchmarks.publishResults()) {
                        postBenchmarkReportToMR()
                    }
                }
            }
            cleanWorkspace()
        }
    }
}

pipeline {
    // Each stage takes its own Mac agent and never waits for a second one while it holds it.
    // So builds cannot block each other.
    agent none
    options {
        // This limit includes the waits for Mac agents. The stages have their own limits.
        timeout(time: 180, unit: 'MINUTES')
        gitLabConnection('GitLabConnection')
        gitlabCommitStatus(name: 'Jenkins')
        ansiColor('xterm')
        throttleJobProperty(
            categories: ['ios-builds'],
            throttleEnabled: true,
            throttleOption: 'category',
            maxConcurrentPerNode: 0,
            maxConcurrentTotal: 3
        )
    }
    post {
        failure {
            updateGitlabCommitStatus name: 'Jenkins', state: 'failed'
        }
        success {
            updateGitlabCommitStatus name: 'Jenkins', state: 'success'
        }
    }
    // Only the main app stage starts with an agent. It decides the test selection while it builds the app.
    // The other stages wait for the selection without an agent, and ask for one only when they have tests to run.
    stages {
        stage('Tests') {
            parallel {
                stage('Main app') {
                    agent { label NODE_LABELS }
                    environment {
                        MEGA_IOS_PROJECT_ID = credentials('MEGA_IOS_PROJECT_ID')
                    }
                    post {
                        always {
                            script {
                                // Releases the waiting stages also when this stage ends before the selection.
                                selectionDone = true
                                envInjector.injectEnvs {
                                    runErrorParsingKit('--is-main-app-target true')
                                    // The Build stage wrote outputs/warnings.md.
                                    postBuildWarnings()
                                    postWarningAboutFilesChanged(10)
                                }
                            }
                        }
                        success {
                            script {
                                envInjector.injectEnvs {
                                    dir("scripts/CodeCoverageParserKit/") {
                                        sh 'swift run CodeCoverageParserKit --should-include-header true --targets \"MEGA.app,MEGAIntent.appex,MEGANotifications.appex,MEGAPicker.appex,MEGAPickerFileProvider.appex,MEGAWidgetExtension.appex\"'
                                    }
                                    postAppSizeToMR()
                                }
                            }
                        }
                        failure {
                            script {
                                mainAppFailed = true
                            }
                        }
                        aborted {
                            script {
                                mainAppFailed = true
                                statusNotifier.postFailure(":x: Build aborted", env.MEGA_IOS_PROJECT_ID)
                            }
                        }
                        cleanup {
                            script {
                                stashMainAppReports()
                                finishTestBranch()
                            }
                            cleanWs(
                                cleanWhenFailure: true,
                                cleanWhenAborted: true,
                                cleanWhenNotBuilt: true,
                                cleanWhenUnstable: true,
                                cleanWhenSuccess: true,
                                disableDeferredWipeout: true,
                                deleteDirs: true
                            )
                        }
                    }
                    // The nested stages share one workspace and run one after another.
                    stages {
                        stage('Setup') {
                            options {
                                timeout(time: 15, unit: 'MINUTES')
                            }
                            steps {
                                withCredentials([gitUsernamePassword(credentialsId: 'Gitlab-Access-Token', gitToolName: 'Default')]) {
                                    script {
                                        envInjector.injectEnvs {
                                            sh "bash scripts/print_ci_environment.sh"
                                            setupProjectDependencies()
                                            postL10nLintReportToMR()
                                        }
                                    }
                                }
                            }
                        }
                        stage('Main app - Build for testing and select tests') {
                            options {
                                timeout(time: 30, unit: 'MINUTES')
                            }
                            steps {
                                withCredentials([gitUsernamePassword(credentialsId: 'Gitlab-Access-Token', gitToolName: 'Default')]) {
                                    script {
                                        envInjector.injectEnvs {
                                            // The build does not need the selection. The other stages wait for it.
                                            parallel(
                                                'Select tests': {
                                                    try {
                                                        selectTests()
                                                    } finally {
                                                        selectionDone = true
                                                    }
                                                },
                                                'Build for testing': {
                                                    gitlabCommitStatus(name: 'Main app - Build for testing') {
                                                        runUnitTestsStepReached = true
                                                        sh "bundle exec fastlane build_app_for_testing"
                                                    }
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                            post {
                                // The report kits read the newest result bundle in derivedData/Logs/Test.
                                // The build bundle is the newest one only now. The test run writes a bundle without build warnings.
                                always {
                                    script {
                                        envInjector.injectEnvs {
                                            runWarningParsingKit()
                                        }
                                    }
                                }
                            }
                        }
                        stage('Main app - Run Unit test and generate code coverage') {
                            options {
                                timeout(time: 30, unit: 'MINUTES')
                            }
                            steps {
                                gitlabCommitStatus(name: 'Main app - Run Unit test and generate code coverage') {
                                    withCredentials([gitUsernamePassword(credentialsId: 'Gitlab-Access-Token', gitToolName: 'Default')]) {
                                        script {
                                            envInjector.injectEnvs {
                                                sh "bundle exec fastlane run_tests_app"
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                stage('Swift Packages - Run Unit test and generate code coverage') {
                    steps {
                        script {
                            waitForSelection()
                            runPackageTestsStage()
                        }
                    }
                }
                stage('Snapshot tests') {
                    steps {
                        script {
                            waitForSelection()
                            runSnapshotTestsStage()
                        }
                    }
                }
                stage('Benchmarks') {
                    steps {
                        script {
                            waitForSelection()
                            runBenchmarksStage()
                        }
                    }
                }
            }
        }
    }
}
