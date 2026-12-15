// ======================================================================
//  Jenkinsfile  -  Emergency Response System  (DevSecOps pipeline)
//
//  checkout -> secrets scan -> unit tests -> SAST -> dependency/IaC scan
//  -> build images -> image scan -> push -> deploy (Ansible) -> smoke test -> DAST
//
//  Security tools run in two modes (build parameter ENFORCE_SECURITY_GATES):
//    false (default) : findings turn the build UNSTABLE (yellow) but the pipeline continues
//    true            : any finding above the threshold FAILS the build (red) and stops it
// ======================================================================

// Every deployable service is one line here (add microservices later).
def SERVICES = [
  [name: 'api',      context: 'backend',  image: 'emergency-api'],
  [name: 'frontend', context: 'frontend', image: 'emergency-frontend'],
]

def TRIVY_IMAGE    = 'aquasec/trivy:0.54.1'
def GITLEAKS_IMAGE = 'zricethezav/gitleaks:v8.18.4'
def ZAP_IMAGE      = 'ghcr.io/zaproxy/zaproxy:stable'
def SCANNER_IMAGE  = 'sonarsource/sonar-scanner-cli:5.0.1'

// Runs the body with $KUBECONFIG pointing at the cluster credential stored in Jenkins.
def withKube(Closure body) {
  withCredentials([file(credentialsId: 'kubeconfig-minikube', variable: 'KUBECONFIG')]) {
    body()
  }
}

// Security steps: in "report" mode a failure only marks the build UNSTABLE.
def securityStep(Closure body) {
  if (params.ENFORCE_SECURITY_GATES) {
    body()
  } else {
    catchError(buildResult: 'UNSTABLE', stageResult: 'UNSTABLE') { body() }
  }
}

pipeline {
  agent any

  options {
    timestamps()
    disableConcurrentBuilds()
    timeout(time: 20, unit: 'MINUTES')
    buildDiscarder(logRotator(numToKeepStr: '10'))
  }

  // "GitHub hook trigger for GITScm polling"
  triggers { githubPush() }

  parameters {
    booleanParam(name: 'ENFORCE_SECURITY_GATES', defaultValue: false,
                 description: 'Fail the build when a security scanner reports findings (tick this for the final demo).')
  }

  environment {
    LANG = 'C.UTF-8'
    LC_ALL = 'C.UTF-8'
    DOCKERHUB      = credentials('dockerhub-creds')   // -> DOCKERHUB_USR / DOCKERHUB_PSW
    SONAR_HOST_URL = 'http://localhost:9000'
    NOTIFY_EMAIL   = 'abhijitdibbidi027@gmail.com'
  }

  stages {

    stage('Init') {
      steps {
        script {
          env.IMAGE_TAG = "${env.BUILD_NUMBER}-${env.GIT_COMMIT.take(7)}"
          currentBuild.displayName = "#${env.BUILD_NUMBER} (${env.IMAGE_TAG})"
        }
        sh '''
          echo "Image tag for this build: $IMAGE_TAG"
          java -version 2>&1 | head -1
          mvn -v | head -1
          docker --version
          ansible --version | head -1
        '''
      }
    }

    stage('Secrets scan (Gitleaks)') {
      steps {
        securityStep {
          sh """
            docker run --rm -v "\$WORKSPACE:/repo" ${GITLEAKS_IMAGE} \\
              detect --source /repo --no-git --redact -v --exit-code 1
          """
        }
      }
    }

    stage('Unit tests (backend)') {
      steps {
        dir('backend') {
          sh 'mvn -B -ntp clean test'
        }
      }
      post {
        always {
          junit allowEmptyResults: true, testResults: 'backend/target/surefire-reports/*.xml'
        }
      }
    }

    stage('SAST (SonarQube)') {
      steps {
        securityStep {
          withCredentials([string(credentialsId: 'sonar-token', variable: 'SONAR_TOKEN')]) {
            // Java backend (the build log shows $SONAR_TOKEN unexpanded; Jenkins masks the value)
            dir('backend') {
              sh '''
                mvn -B -ntp org.sonarsource.scanner.maven:sonar-maven-plugin:3.11.0.3922:sonar \\
                  -Dsonar.host.url="$SONAR_HOST_URL" -Dsonar.token="$SONAR_TOKEN" \\
                  -Dsonar.projectKey=emergency-api \\
                  -Dsonar.projectName="Emergency API" \\
                  -Dsonar.qualitygate.wait=true \\
                  -Dsonar.qualitygate.timeout=300
              '''
            }
            // React frontend
            sh """
              docker run --rm --network host \\
                -e SONAR_HOST_URL="\$SONAR_HOST_URL" -e SONAR_TOKEN="\$SONAR_TOKEN" \\
                -v "\$WORKSPACE/frontend:/usr/src" ${SCANNER_IMAGE} \\
                -Dsonar.projectKey=emergency-frontend \\
                -Dsonar.projectName="Emergency Frontend" \\
                -Dsonar.sources=src \\
                -Dsonar.qualitygate.wait=true
            """
          }
        }
      }
    }

    // Only runs when the repository contains Go code (e.g. a future Go microservice).
    stage('SAST (gosec, Go only)') {
      when {
        expression { sh(returnStatus: true, script: "find . -name go.mod -not -path './*/node_modules/*' | grep -q .") == 0 }
      }
      steps {
        securityStep {
          sh 'docker run --rm -v "$WORKSPACE:/src" -w /src securego/gosec:latest -exclude-generated ./...'
        }
      }
    }

    stage('Dependencies + IaC scan (Trivy fs)') {
      steps {
        securityStep {
          sh """
            docker run --rm -v trivy-cache:/root/.cache/ -v "\$WORKSPACE:/src" ${TRIVY_IMAGE} \\
              fs --scanners vuln,secret,misconfig --severity HIGH,CRITICAL \\
              --ignore-unfixed --exit-code 1 /src
          """
        }
      }
    }

    stage('Build Docker images') {
      steps {
        script {
          for (svc in SERVICES) {
            def repo = "${env.DOCKERHUB_USR}/${svc.image}"
            sh "docker build -t ${repo}:${env.IMAGE_TAG} -t ${repo}:latest ${svc.context}"
          }
        }
      }
    }

    stage('Image scan (Trivy image)') {
      steps {
        securityStep {
          script {
            for (svc in SERVICES) {
              def ref = "${env.DOCKERHUB_USR}/${svc.image}:${env.IMAGE_TAG}"
              sh """
                docker run --rm -v trivy-cache:/root/.cache/ -v /var/run/docker.sock:/var/run/docker.sock \\
                  ${TRIVY_IMAGE} image --severity CRITICAL --ignore-unfixed --exit-code 1 ${ref}
              """
            }
          }
        }
      }
    }

    stage('Push to Docker Hub') {
      steps {
        sh 'echo "$DOCKERHUB_PSW" | docker login -u "$DOCKERHUB_USR" --password-stdin'
        script {
          for (svc in SERVICES) {
            def repo = "${env.DOCKERHUB_USR}/${svc.image}"
            sh "docker push ${repo}:${env.IMAGE_TAG}"
            sh "docker push ${repo}:latest"
          }
        }
      }
    }

    stage('Deploy to Kubernetes (Ansible)') {
      steps {
        withKube {
          dir('ansible') {
            sh '''
                export LANG=C.UTF-8
                export LC_ALL=C.UTF-8

                ansible-playbook playbooks/deploy.yml \
                  -e dockerhub_user="$DOCKERHUB_USR" \
                  -e image_tag="$IMAGE_TAG"
            '''
          }
        }
      }
    }

    stage('Smoke test') {
      steps {
        withKube {
          sh '''
            NODE_IP=$(kubectl get nodes -o jsonpath='{.items[0].status.addresses[?(@.type=="InternalIP")].address}')
            echo "Application URL: http://$NODE_IP:30080"
            curl -fsS --retry 20 --retry-delay 5 --retry-connrefused "http://$NODE_IP:30080/api/health"
            echo
            curl -fsS "http://$NODE_IP:30080/" -o /dev/null && echo "Frontend is serving"
          '''
        }
      }
    }

    stage('DAST (OWASP ZAP baseline)') {
      steps {
        securityStep {
          withKube {
            sh """
              NODE_IP=\$(kubectl get nodes -o jsonpath='{.items[0].status.addresses[?(@.type=="InternalIP")].address}')
              mkdir -p zap && chmod 777 zap

              docker run --rm --network host \
                -v "\$WORKSPACE/zap:/zap/wrk:rw" ${ZAP_IMAGE} \
                zap-baseline.py \
                -t "http://\$NODE_IP:30080" \
                -r zap-baseline.html \
                -I
            """
          }
        }
      }
    }
  } 

  post {
    always {
      archiveArtifacts artifacts: 'zap/*.html', allowEmptyArchive: true
      sh 'docker logout || true'
      sh 'docker image prune -f || true'
    }

    success {
      echo "Build OK - tag ${env.IMAGE_TAG} deployed."
      emailext(
        to: "${env.NOTIFY_EMAIL}",
        subject: "SUCCESS: ${env.JOB_NAME} #${env.BUILD_NUMBER}",
        body: """
          Build completed successfully.

          Job: ${env.JOB_NAME}
          Build: #${env.BUILD_NUMBER}
          Image tag: ${env.IMAGE_TAG}

          Application deployed successfully.
          Build URL: ${env.BUILD_URL}
        """
      )
    }

    unstable {
      echo 'Build finished but a security scanner reported findings - read the yellow stages.'
      emailext(
        to: "${env.NOTIFY_EMAIL}",
        subject: "UNSTABLE: ${env.JOB_NAME} #${env.BUILD_NUMBER}",
        body: """
          Build completed, but one or more security scanners reported findings.

          Job: ${env.JOB_NAME}
          Build: #${env.BUILD_NUMBER}
          Image tag: ${env.IMAGE_TAG}

          Check the yellow stages and Console Output.
          Build URL: ${env.BUILD_URL}
        """
      )
    }

    failure {
      echo 'Build FAILED - open Console Output and read the first red error.'
      emailext(
        to: "${env.NOTIFY_EMAIL}",
        subject: "FAILED: ${env.JOB_NAME} #${env.BUILD_NUMBER}",
        body: """
          Build failed.

          Job: ${env.JOB_NAME}
          Build: #${env.BUILD_NUMBER}
          Image tag: ${env.IMAGE_TAG}

          Check Console Output for the failure.
          Build URL: ${env.BUILD_URL}
        """
      )
    }

    aborted {
      emailext(
        to: "${env.NOTIFY_EMAIL}",
        subject: "ABORTED: ${env.JOB_NAME} #${env.BUILD_NUMBER}",
        body: """
          Build was aborted.

          Job: ${env.JOB_NAME}
          Build: #${env.BUILD_NUMBER}
          Build URL: ${env.BUILD_URL}
        """
      )
    }
  }
}
