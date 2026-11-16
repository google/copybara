#!/bin/bash -e

# Build script for Google Cloud Build

function log() {
  d=$(date +'%Y-%m-%d %H:%M:%S')
  echo $d" "$1
}

log "Setting up Copybara test env"

log "Fetching dependencies"
log "Running apt-get update --fix-missing"

apt-get update --fix-missing
apt-get install -y locales
apt-get install -y mercurial
apt-get install -y lsb-release
apt-get install -y software-properties-common
apt install -y openjdk-25-jdk openjdk-25-jre
add-apt-repository ppa:git-core/ppa -y
apt install git -y

apt-get install -y quilt

log "Installing jj"
apt-get install -y curl
# jj release that the jj tests run against. Update JJ_SHA256 together with it.
readonly JJ_VERSION=0.47.1
# sha256 of the jj-v${JJ_VERSION}-x86_64-unknown-linux-musl.tar.gz release asset.
readonly JJ_SHA256=d4b657f622ee50929c8916466dfa3d6a6c17a0a32b50e7b2c793707ec9ebcad7
jj_tmp_dir=$(mktemp -d)
jj_tarball="${jj_tmp_dir}/jj.tar.gz"
curl -fsSL --retry 3 -o "${jj_tarball}" \
  "https://github.com/jj-vcs/jj/releases/download/v${JJ_VERSION}/jj-v${JJ_VERSION}-x86_64-unknown-linux-musl.tar.gz"
echo "${JJ_SHA256}  ${jj_tarball}" | sha256sum -c -
tar -xzf "${jj_tarball}" -C "${jj_tmp_dir}"
# Tests find jj on PATH. .bazelrc passes the container's PATH to tests
# (test --test_env=PATH); keep that, since Bazel's default test PATH may not
# include /usr/local/bin.
install -m 0755 "${jj_tmp_dir}/jj" /usr/local/bin/jj
rm -rf "${jj_tmp_dir}"

log "Extracting Bazel"
# Only because first time it extracts the installation
bazel version


echo "-----------------------------------"
echo "Versions:"
lsb_release -a
hg --version | grep "(version" | sed 's/.*[(]version \([^ ]*\)[)].*/Mercurial: \1/'
git --version | sed 's/git version/Git:/'
bazel version | grep "Build label" | sed 's/Build label:/Bazel:/'
java -version
echo "Quilt:"
quilt --version
echo "jj:"
jj --version
echo "-----------------------------------"

log "Setting Locale"
export LANGUAGE=en_US.UTF-8
export LANG=en_US.UTF-8
export LC_ALL=en_US.UTF-8
locale-gen en_US.UTF-8
update-locale LANG=en_US.UTF-8

log "Setup Complete"
