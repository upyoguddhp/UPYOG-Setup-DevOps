
import org.egov.jenkins.ConfigParser
import org.egov.jenkins.models.BuildConfig
import org.egov.jenkins.models.JobConfig

import static org.egov.jenkins.ConfigParser.getCommonBasePath

def call(Map pipelineParams) {

    node('docker-builder') {

        def scmVars

        String selectedBranch = params.BRANCH ?: 'origin/master'

        String branchName = selectedBranch
            .replaceFirst('^origin/', '')
            .replaceFirst('^refs/heads/', '')

        String branchTag = branchName.replaceAll("/", "-")

        String REPO_NAME = env.REPO_NAME ?: "docker.io/upyoguddhp"

        boolean noPushImage = (env.NO_PUSH ?: "false").toBoolean()

        // ==========================================
        // CHECKOUT APPLICATION SOURCE CODE
        // ==========================================

        stage('Checkout Branch') {

            echo "Selected branch: ${branchName}"

            scmVars = checkout([
                $class: 'GitSCM',

                branches: [[
                    name: "refs/remotes/origin/${branchName}"
                ]],

                userRemoteConfigs: [[
                    url: scm.userRemoteConfigs[0].url,

                    credentialsId: scm.userRemoteConfigs[0].credentialsId,

                    refspec: "+refs/heads/${branchName}:refs/remotes/origin/${branchName}"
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
        }

        scmVars['BRANCH'] = branchTag

        // ==========================================
        // VERIFY DOCKER ENVIRONMENT
        // ==========================================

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

                test -x /scripts/get_application_version.sh
                test -x /scripts/get_folder_commit.sh
            '''
        }

        // ==========================================
        // READ SERVICE BUILD CONFIGURATION
        // ==========================================

        def yaml = readYaml file: pipelineParams.configFile

        List<JobConfig> jobConfigs =
            ConfigParser.parseConfig(yaml, env)

        if (!jobConfigs) {
            error("No matching build configuration found.")
        }

        List<String> builtImages = []

        // ==========================================
        // PROCESS SERVICE BUILD CONFIGURATIONS
        // ==========================================

        for (int i = 0; i < jobConfigs.size(); i++) {

            JobConfig jobConfig = jobConfigs.get(i)

            stage('Parse Latest Git Commit') {

                withEnv([
                    "BUILD_PATH=${jobConfig.getBuildConfigs().get(0).getWorkDir()}"
                ]) {

                    scmVars['VERSION'] = sh(
                        script: '/scripts/get_application_version.sh "$BUILD_PATH"',
                        returnStdout: true
                    ).trim()

                    scmVars['ACTUAL_COMMIT'] = sh(
                        script: '/scripts/get_folder_commit.sh "$BUILD_PATH"',
                        returnStdout: true
                    ).trim()
                }

                echo "Branch  : ${scmVars.BRANCH}"
                echo "Version : ${scmVars.VERSION}"
                echo "Commit  : ${scmVars.ACTUAL_COMMIT}"
            }

            // ======================================
            // BUILD SERVICE AND DATABASE IMAGES
            // ======================================

            for (int j = 0;
                 j < jobConfig.getBuildConfigs().size();
                 j++) {

                BuildConfig buildConfig =
                    jobConfig.getBuildConfigs().get(j)

                String dockerFile = buildConfig.getDockerFile()

                String buildContext = buildConfig.getContext()

                String imageName = buildConfig.getImageName()

                if (!fileExists(buildConfig.getWorkDir())) {
                    error("Working directory not found: ${buildConfig.getWorkDir()}")
                }

                if (!fileExists(dockerFile)) {
                    error("Dockerfile not found: ${dockerFile}")
                }

                if (!fileExists(buildContext)) {
                    error("Build context not found: ${buildContext}")
                }

                String workDir = buildConfig.getWorkDir()
                    .replaceFirst(
                        getCommonBasePath(
                            buildConfig.getWorkDir(),
                            dockerFile
                        ),
                        "./"
                    )

                String image

                if (branchName.equalsIgnoreCase("master")) {

                    image = "${REPO_NAME}/${imageName}:v${scmVars.VERSION}-${scmVars.ACTUAL_COMMIT}-${env.BUILD_NUMBER}"

                } else {

                    image = "${REPO_NAME}/${imageName}:${branchTag}-${scmVars.ACTUAL_COMMIT}-${env.BUILD_NUMBER}"
                }

                stage("Build ${imageName}") {

                    echo "======================================"
                    echo "Image      : ${image}"
                    echo "Dockerfile : ${dockerFile}"
                    echo "Context    : ${buildContext}"
                    echo "Work Dir   : ${workDir}"
                    echo "NO_PUSH    : ${noPushImage}"
                    echo "======================================"

                    withEnv([
                        "DOCKER_BUILDKIT=1",
                        "IMAGE_NAME=${image}",
                        "DOCKERFILE_PATH=${dockerFile}",
                        "BUILD_CONTEXT=${buildContext}",
                        "WORK_DIR=${workDir}",
                        "NO_PUSH_IMAGE=${noPushImage}"
                    ]) {

                        withCredentials([

                            usernamePassword(
                                credentialsId: 'docker-creds',
                                usernameVariable: 'DOCKER_USERNAME',
                                passwordVariable: 'DOCKER_PASSWORD'
                            ),

                            string(
                                credentialsId: 'git-access-token',
                                variable: 'GIT_ACCESS_TOKEN'
                            ),

                            usernamePassword(
                                credentialsId: 'nexus-credentials',
                                usernameVariable: 'NEXUS_USERNAME',
                                passwordVariable: 'NEXUS_PASSWORD'
                            ),

                            usernamePassword(
                                credentialsId: 'ci-db-credentials',
                                usernameVariable: 'CI_DB_USER',
                                passwordVariable: 'CI_DB_PWD'
                            ),

                            file(
                                credentialsId: 'hp-udd-prod',
                                variable: 'ENV_FILE'
                            )

                        ]) {

                            sh '''
                                set -eu
                                set +x

                                export DOCKER_CONFIG=$(mktemp -d)

                                ENV_TARGET="$BUILD_CONTEXT/.env"

                                if [ -e "$ENV_TARGET" ]; then
                                    echo "Existing .env found; refusing to overwrite"
                                    rm -rf "$DOCKER_CONFIG"
                                    exit 1
                                fi

                                cleanup() {
                                    rm -f "$ENV_TARGET"
                                    rm -rf "$DOCKER_CONFIG"
                                }

                                trap cleanup EXIT

                                echo "Logging into Docker Hub"

                                printf '%s' "$DOCKER_PASSWORD" | \
                                    docker login \
                                    --username "$DOCKER_USERNAME" \
                                    --password-stdin

                                cp "$ENV_FILE" "$ENV_TARGET"

                                echo "Starting Docker Build"

                                docker build \
                                    --progress=plain \
                                    --file "$DOCKERFILE_PATH" \
                                    --build-arg WORK_DIR="$WORK_DIR" \
                                    --build-arg token="$GIT_ACCESS_TOKEN" \
                                    --build-arg nexusUsername="$NEXUS_USERNAME" \
                                    --build-arg nexusPassword="$NEXUS_PASSWORD" \
                                    --build-arg ciDbUsername="$CI_DB_USER" \
                                    --build-arg ciDbpassword="$CI_DB_PWD" \
                                    --tag "$IMAGE_NAME" \
                                    "$BUILD_CONTEXT"

                                echo "Docker build completed"

                                if [ "$NO_PUSH_IMAGE" = "true" ]; then

                                    echo "NO_PUSH enabled. Skipping Docker Hub push."

                                else

                                    echo "Pushing image: $IMAGE_NAME"

                                    docker push "$IMAGE_NAME"

                                    echo "Image pushed successfully"

                                fi
                            '''
                        }
                    }

                    builtImages.add(image)
                }
            }
        }

        // ==========================================
        // BUILD SUMMARY
        // ==========================================

        stage('Build Summary') {

            echo "======================================"
            echo "BUILD COMPLETED SUCCESSFULLY"
            echo "======================================"

            for (String builtImage : builtImages) {
                echo "${builtImage}"
            }

            echo "Total images built: ${builtImages.size()}"

            sh 'docker system df'
        }
    }
}
