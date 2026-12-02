
import org.egov.jenkins.ConfigParser
import org.egov.jenkins.Utils
import org.egov.jenkins.models.JobConfig
import org.egov.jenkins.models.BuildConfig

def call(Map params) {

    node('docker-builder') {

        List<String> gitUrls = params.urls

        String configFile = './build/build-config.yml'

        Map<String, List<JobConfig>> jobConfigMap = new HashMap<>()

        StringBuilder jobDslScript = new StringBuilder()

        List<JobConfig> allJobConfigs = new ArrayList<>()

        Set<String> repoSet = new HashSet<>()

        stage('Checkout Repositories') {

            for (int i = 0; i < gitUrls.size(); i++) {

                String dirName = Utils.getDirName(gitUrls[i])

                dir(dirName) {

                    git url: gitUrls[i],
                        credentialsId: 'git_read'

                    def yaml = readYaml file: configFile

                    List<JobConfig> jobConfigs =
                        ConfigParser.populateConfigs(yaml.config, env)

                    jobConfigMap.put(gitUrls[i], jobConfigs)

                    allJobConfigs.addAll(jobConfigs)
                }
            }
        }

        stage('Generate Jenkins Folders') {

            List<String> folders =
                Utils.foldersToBeCreatedOrUpdated(allJobConfigs, env)

            for (int j = 0; j < folders.size(); j++) {

                jobDslScript.append("""
                    folder("${folders[j]}")
                """)
            }
        }

        stage('Generate Pipeline Definitions') {

            for (def entry : jobConfigMap.entrySet()) {

                List<JobConfig> jobConfigs = entry.getValue()

                for (int i = 0; i < jobConfigs.size(); i++) {

                    JobConfig jobConfig = jobConfigs.get(i)

                    for (int j = 0;
                         j < jobConfig.getBuildConfigs().size();
                         j++) {

                        BuildConfig buildConfig =
                            jobConfig.getBuildConfigs().get(j)

                        repoSet.add(buildConfig.getImageName())
                    }

                    jobDslScript.append("""
                        pipelineJob("${jobConfig.getName()}") {

                            logRotator(-1, 5, -1, -1)

                            parameters {

                                gitParameterDefinition {

                                    name('BRANCH')
                                    type('PT_BRANCH_TAG')
                                    description('Select branch or tag')
                                    branch('')
                                    useRepository('')
                                    defaultValue('origin/master')
                                    branchFilter('.*')
                                    tagFilter('*')
                                    sortMode('ASCENDING_SMART')
                                    selectedValue('DEFAULT')
                                    quickFilterEnabled(true)
                                    listSize('5')
                                }

                                booleanParam(
                                    'NO_PUSH',
                                    false,
                                    'Build Docker image without pushing'
                                )
                            }

                            definition {

                                cpsScm {

                                    scm {

                                        git {

                                            remote {

                                                url("${entry.getKey()}")
                                                credentials('git_read')
                                            }

                                            branch('\${BRANCH}')

                                            scriptPath('Jenkinsfile')

                                            extensions { }
                                        }
                                    }
                                }
                            }
                        }
                    """)
                }
            }
        }

        stage('Building Jobs') {

            jobDsl scriptText: jobDslScript.toString()
        }

        stage('Docker Repository Summary') {

            echo "Total Docker repositories: ${repoSet.size()}"

            for (String repoName : repoSet) {

                echo "Docker repository: upyoguddhp/${repoName}"
            }
        }

        stage('Seed Job Completed') {

            echo 'All Jenkins build jobs generated successfully.'

            echo 'Kubernetes is not required.'
        }
    }
}
