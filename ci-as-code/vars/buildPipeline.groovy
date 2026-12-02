
import org.egov.jenkins.ConfigParser
import org.egov.jenkins.models.BuildConfig
import org.egov.jenkins.models.JobConfig

import static org.egov.jenkins.ConfigParser.getCommonBasePath

library 'ci-libs'

def call(Map pipelineParams) {

    node('docker-builder') {

        def scmVars = [:]

        String selectedBranch = (
            params.BRANCH ?: 'origin/master'
        ).toString()

        String branchName = selectedBranch
            .replaceFirst(/^origin\//, '')
            .replaceFirst(/^refs\/heads\//, '')

        String branchTag = branchName.replaceAll(
            /[^a-zA-Z0-9_.-]/, '-'
        )

        String REPO_NAME = env.REPO_NAME ?:
            'docker.io/upyoguddhp'

        boolean noPush = (
            params.NO_PUSH ?: env.NO_PUSH ?: 'false'
        ).toString().toBoolean()

        /*
         * Environment file injection is disabled by default.
         * Enable only for applications that require it.
         */
        boolean injectEnvFile = (
            pipelineParams.injectEnvFile ?:
            params.INJECT_ENV_FILE ?:
            env.INJECT_ENV_FILE ?:
            'false'
        ).toString().toBoolean()

        List<String> builtImages = []

        /*
         * STAGE 1: Checkout selected branch
         */
        stage('Checkout Branch') {

            echo "Selected branch: ${branchName}"

            scmVars = checkout([
                $class: 'GitSCM',

                branches: [[
                    name: "*/${branchName}"
                ]],

                userRemoteConfigs: [[
                    url: scm.userRemoteConfigs[0].url,

                    credentialsId:
                        scm.userRemoteConfigs[0].credentialsId,

                    refspec:
                        "+refs/heads/${branchName}:" +
                        "refs/remotes/origin/${branchName}"
                ]],

                extensions: [

                    [
                        $class: 'CloneOption',
                        shallow: false,
                        noTags: true,
                        honorRefspec: true,
                        timeout: 60
                    ],

                    [
                        $class: 'CheckoutOption',
                        timeout: 60
                    ]
                ]
            ])

            scmVars['BRANCH'] = branchTag
        }

        /*
         * STAGE 2: Verify Docker and versioning scripts
         */
        stage('Verify Docker Environment') {

            sh '''
                set -e

                echo "=== Git ==="
                git --version

                echo "=== Docker ==="
                docker version

                echo "=== Docker Engine ==="
                docker info

                echo "=== Version Scripts ==="

                if [ ! -x /scripts/get_application_version.sh ]; then
                    echo "ERROR: get_application_version.sh missing or not executable"
                    exit 1
                fi

                if [ ! -x /scripts/get_folder_commit.sh ]; then
                    echo "ERROR: get_folder_commit.sh missing or not executable"
                    exit 1
                fi

                echo "Docker environment is ready"
            '''
        }

        /*
         * STAGE 3: Read UPYOG build configuration
         */
        List<JobConfig> jobConfigs = []

        stage('Read Build Configuration') {

            if (!pipelineParams.configFile) {
                error 'Build configuration file was not provided'
            }

            if (!fileExists(pipelineParams.configFile)) {
                error(
                    "Build configuration file not found: " +
                    "${pipelineParams.configFile}"
                )
            }

            echo "Config file: ${pipelineParams.configFile}"

            def yaml = readYaml(
                file: pipelineParams.configFile
            )

            jobConfigs = ConfigParser.parseConfig(
                yaml,
                env
            )

            if (!jobConfigs || jobConfigs.isEmpty()) {
                error 'No build configurations found'
            }

            echo "Job configurations: ${jobConfigs.size()}"
            echo "Docker repository: ${REPO_NAME}"
            echo "Branch: ${branchName}"
            echo "NO_PUSH: ${noPush}"
            echo "INJECT_ENV_FILE: ${injectEnvFile}"
        }

        /*
         * STAGE 4: Process all job configurations
         */
        for (int i = 0; i < jobConfigs.size(); i++) {

            JobConfig jobConfig = jobConfigs.get(i)

            if (!jobConfig.getBuildConfigs() ||
                jobConfig.getBuildConfigs().isEmpty()) {

                error "No build configurations for job ${i + 1}"
            }

            /*
             * Extract application version and folder commit
             */
            stage("Parse Latest Git Commit ${i + 1}") {

                String buildPath = jobConfig
                    .getBuildConfigs()
                    .get(0)
                    .getWorkDir()

                withEnv([
                    "BUILD_PATH=${buildPath}"
                ]) {

                    scmVars['VERSION'] = sh(
                        script: '''
                            /scripts/get_application_version.sh "$BUILD_PATH"
                        ''',
                        returnStdout: true
                    ).trim()

                    scmVars['ACTUAL_COMMIT'] = sh(
                        script: '''
                            /scripts/get_folder_commit.sh "$BUILD_PATH"
                        ''',
                        returnStdout: true
                    ).trim()
                }

                if (!scmVars['ACTUAL_COMMIT']) {
                    error "Unable to determine folder Git commit"
                }

                if (branchName.equalsIgnoreCase('master') &&
                    !scmVars['VERSION']) {

                    error "Unable to determine application version"
                }

                echo "======================================"
                echo "Application version : ${scmVars.VERSION}"
                echo "Folder commit       : ${scmVars.ACTUAL_COMMIT}"
                echo "Branch              : ${branchTag}"
                echo "Build number        : ${env.BUILD_NUMBER}"
                echo "======================================"
            }

            /*
             * Process service and database Docker images
             */
            for (
                int j = 0;
                j < jobConfig.getBuildConfigs().size();
                j++
            ) {

                BuildConfig buildConfig = jobConfig
                    .getBuildConfigs()
                    .get(j)

                String imageName = buildConfig.getImageName()

                String dockerFile = buildConfig.getDockerFile()

                String buildContext = buildConfig.getContext()

                String originalWorkDir = buildConfig.getWorkDir()

                stage("Build ${imageName}") {

                    /*
                     * Validate build configuration
                     */
                    if (!fileExists(originalWorkDir)) {
                        error(
                            "Working directory not found: " +
                            "${originalWorkDir}"
                        )
                    }

                    if (!fileExists(dockerFile)) {
                        error(
                            "Dockerfile not found: ${dockerFile}"
                        )
                    }

                    if (!fileExists(buildContext)) {
                        error(
                            "Build context not found: " +
                            "${buildContext}"
                        )
                    }

                    /*
                     * Preserve original UPYOG work directory logic
                     */
                    String workDir = originalWorkDir.replaceFirst(
                        getCommonBasePath(
                            originalWorkDir,
                            dockerFile
                        ),
                        './'
                    )

                    /*
                     * Preserve original image tagging convention
                     */
                    String imageTag

                    if (branchName.equalsIgnoreCase('master')) {

                        imageTag =
                            "v${scmVars.VERSION}-" +
                            "${scmVars.ACTUAL_COMMIT}-" +
                            "${env.BUILD_NUMBER}"

                    } else {

                        imageTag =
                            "${branchTag}-" +
                            "${scmVars.ACTUAL_COMMIT}-" +
                            "${env.BUILD_NUMBER}"
                    }

                    String image =
                        "${REPO_NAME}/${imageName}:${imageTag}"

                    echo "======================================"
                    echo "Image      : ${image}"
                    echo "Dockerfile : ${dockerFile}"
                    echo "Context    : ${buildContext}"
                    echo "Work Dir   : ${workDir}"
                    echo "NO_PUSH    : ${noPush}"
                    echo "Inject ENV : ${injectEnvFile}"
                    echo "======================================"

                    withEnv([

                        "IMAGE_NAME=${image}",

                        "DOCKERFILE_PATH=${dockerFile}",

                        "BUILD_CONTEXT=${buildContext}",

                        "WORK_DIR=${workDir}",

                        "NO_PUSH=${noPush}",

                        "INJECT_ENV_FILE=${injectEnvFile}",

                        "DOCKER_BUILDKIT=1"

                    ]) {

                        /*
                         * Docker Hub is the only mandatory
                         * build credential.
                         */
                        def buildCredentials = [

                            usernamePassword(
                                credentialsId: 'docker-creds',

                                usernameVariable:
                                    'DOCKER_USERNAME',

                                passwordVariable:
                                    'DOCKER_PASSWORD'
                            )
                        ]

                        /*
                         * Bind environment file only when enabled.
                         */
                        if (injectEnvFile) {

                            buildCredentials.add(

                                file(
                                    credentialsId: 'hp-udd-prod',
                                    variable: 'ENV_FILE'
                                )
                            )
                        }

                        withCredentials(buildCredentials) {

                            sh '''
                                set +x
                                set -eu

                                export DOCKER_CONFIG="$(mktemp -d)"

                                ENV_TARGET=""
                                ENV_CREATED="false"

                                cleanup() {

                                    if [ "$ENV_CREATED" = "true" ]; then
                                        rm -f -- "$ENV_TARGET"
                                    fi

                                    if [ -n "${DOCKER_CONFIG:-}" ]; then
                                        rm -rf -- "$DOCKER_CONFIG"
                                    fi
                                }

                                trap cleanup EXIT
                                trap 'exit 130' INT
                                trap 'exit 143' TERM

                                echo "======================================"
                                echo "Docker Hub Authentication"
                                echo "======================================"

                                printf '%s' "$DOCKER_PASSWORD" |
                                    docker login docker.io \
                                        --username "$DOCKER_USERNAME" \
                                        --password-stdin

                                /*
                                */
                            '''.replace('/*\n                                */', '') + '''

                                if [ "$INJECT_ENV_FILE" = "true" ]; then

                                    ENV_TARGET="$BUILD_CONTEXT/.env"

                                    if [ -e "$ENV_TARGET" ] || [ -L "$ENV_TARGET" ]; then
                                        echo "ERROR: .env already exists"
                                        echo "Refusing to overwrite existing file"
                                        exit 1
                                    fi

                                    echo "Injecting application environment file"

                                    ENV_CREATED="true"

                                    cp "$ENV_FILE" "$ENV_TARGET"

                                    chmod 600 "$ENV_TARGET"

                                else

                                    echo "Environment file injection skipped"

                                fi

                                echo "======================================"
                                echo "Building Docker image"
                                echo "$IMAGE_NAME"
                                echo "======================================"

                                docker build \
                                    --progress=plain \
                                    --file "$DOCKERFILE_PATH" \
                                    --build-arg WORK_DIR="$WORK_DIR" \
                                    --tag "$IMAGE_NAME" \
                                    "$BUILD_CONTEXT"

                                echo "======================================"
                                echo "Docker image built successfully"
                                echo "$IMAGE_NAME"
                                echo "======================================"

                                if [ "$NO_PUSH" = "true" ]; then

                                    echo "NO_PUSH enabled"
                                    echo "Image retained locally"

                                else

                                    echo "Pushing image to Docker Hub"

                                    docker push "$IMAGE_NAME"

                                    echo "======================================"
                                    echo "Image pushed successfully"
                                    echo "$IMAGE_NAME"
                                    echo "======================================"

                                fi

                                docker image inspect "$IMAGE_NAME" \
                                    --format 'Image ID: {{.Id}}'

                            '''
                        }
                    }

                    builtImages.add(image)

                    echo "Completed: ${image}"
                }
            }
        }

        /*
         * STAGE 5: Build summary
         */
        stage('Build Summary') {

            echo "======================================"
            echo "UPYOG BUILD COMPLETED SUCCESSFULLY"
            echo "======================================"

            echo "Branch       : ${branchName}"
            echo "Build Number : ${env.BUILD_NUMBER}"
            echo "Total Images : ${builtImages.size()}"
            echo "NO_PUSH      : ${noPush}"

            for (int k = 0; k < builtImages.size(); k++) {

                echo "${k + 1}. ${builtImages.get(k)}"
            }

            if (noPush) {

                echo "Images are available locally"

            } else {

                echo "Images have been pushed to Docker Hub"
            }

            echo "======================================"
            echo "No Kubernetes deployment performed"
            echo "======================================"

            currentBuild.description =
                "${branchTag} | " +
                "${builtImages.size()} image(s) | " +
                "${noPush ? 'Local build' : 'Docker Hub'}"
        }
    }
}
