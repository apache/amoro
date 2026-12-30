# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements. See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership. The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License. You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied. See the License for the
# specific language governing permissions and limitations
# under the License.


"""Protect complete upstream grants and distribution attribution."""
import io
from pathlib import Path
import tarfile
import tempfile
import unittest
import zipfile

from check_release_license_repairs import check_tar, check_jar
from check_javadoc_fat_licenses import check as check_fat

ROOT = Path(__file__).resolve().parents[2]


class ReleaseLicenseAttributionsTest(unittest.TestCase):
    def check_archive(self, snappy=False, main=None, notice=None, terms=None,
                      activation_terms=True, icu_terms=True):
        files = {
            "LICENSE": (main or (ROOT / "LICENSE-binary").read_text()).encode(),
            "NOTICE": (notice or (ROOT / "NOTICE-binary").read_text()).encode(),
            "README-LICENSES": (ROOT / "dist/src/main/amoro-bin/README-LICENSES").read_bytes(),
        }
        def jar(name, members):
            data = io.BytesIO()
            with zipfile.ZipFile(data, "w") as archive:
                for path, content in members.items():
                    archive.writestr(path, content)
            files["lib/" + name] = data.getvalue()
        if snappy:
            for version in ["1.1.10.5"]:
                jar("snappy-java-" + version + ".jar", {
                    "org/xerial/snappy/native/Linux/x86_64/libsnappyjava.so": b"fixture"})
            target = ROOT / "licenses-binary/LICENSE.snappy-java"
            if target.exists():
                files["licenses/LICENSE.snappy-java"] = target.read_bytes() if terms is None else terms
        jar("jta-1.1.jar", {"javax/transaction/Transaction.class": b"fixture"})
        activation = {"javax/activation/DataHandler.class": b"fixture"}
        if activation_terms:
            activation["META-INF/LICENSE.txt"] = (
                b"COMMON DEVELOPMENT AND DISTRIBUTION LICENSE (CDDL) Version 1.0\n"
                b"10. RESPONSIBILITY FOR CLAIMS.\n"
                b"NOTICE PURSUANT TO SECTION 9 OF THE COMMON DEVELOPMENT AND DISTRIBUTION LICENSE (CDDL)"
            )
        jar("activation-1.1.1.jar", activation)
        icu_license = (ROOT / "licenses-binary/LICENSE.icu4j").read_bytes()
        jar("icu4j-69.1.jar", {
            "com/ibm/icu/impl/ICUData.class": b"fixture",
            "LICENSE": icu_license,
        })
        if icu_terms:
            files["licenses/LICENSE.icu4j"] = icu_license
        jar("amoro-shade-zookeeper-3-3.9.1-0.7.0-incubating.jar", {
            "org/apache/amoro/shade/zookeeper3/org/apache/zookeeper/version/Info.class": b"fixture"})
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "fixture-bin-hadoop3.tar.gz"
            with tarfile.open(path, "w:gz") as archive:
                for name, content in files.items():
                    member = tarfile.TarInfo("amoro/" + name)
                    member.size = len(content)
                    archive.addfile(member, io.BytesIO(content))
            return check_tar(path)

    def test_fat_component_checks_do_not_depend_on_audit_snapshots_or_release_version(self):
        cases = [("amoro-metrics-prometheus", "maven:com.esotericsoftware:minlog:1.3.0"),
                 ("amoro-optimizer-flink", "args4j")]
        with tempfile.TemporaryDirectory() as temp:
            for module, component in cases:
                path = Path(temp) / (module + "-0.9.99-incubating-jar-with-dependencies.jar")
                with zipfile.ZipFile(path, "w") as archive:
                    archive.writestr("META-INF/LICENSE", (ROOT / "LICENSE").read_bytes())
                self.assertIn("Missing component attribution: " + component, check_fat(path)["issues"])

    def test_native_snappy_requires_root_disclosure_and_complete_terms(self):
        self.assertEqual(self.check_archive(snappy=True), [])
        main = (ROOT / "LICENSE-binary").read_text().replace("licenses/LICENSE.snappy-java", "missing-pointer")
        self.assertTrue(any("Snappy" in i for i in self.check_archive(snappy=True, main=main)))

    def test_native_snappy_truncated_grant_is_rejected(self):
        text = (ROOT / "licenses-binary/LICENSE.snappy-java").read_bytes()
        text = text.replace(b"IN NO EVENT SHALL THE", b"")
        self.assertTrue(any("Snappy" in i for i in self.check_archive(snappy=True, terms=text)))

    def test_jta_is_not_restricted_to_hadoop2(self):
        main = (ROOT / "LICENSE-binary").read_text().replace(
            "lib/jta-1.1.jar", "lib/jta-1.1.jar (Hadoop 2)")
        self.assertTrue(any("JTA" in i for i in self.check_archive(main=main)))

    def test_activation_and_icu4j_attributions_are_required(self):
        main = (ROOT / "LICENSE-binary").read_text().replace(
            "javax.activation:activation", "javax.activation:removed")
        self.assertTrue(any("javax.activation" in i for i in self.check_archive(main=main)))
        main = (ROOT / "LICENSE-binary").read_text().replace(
            "com.ibm.icu:icu4j", "com.ibm.icu:removed")
        self.assertTrue(any("icu4j" in i for i in self.check_archive(main=main)))

    def test_binary_dependencies_require_license_text(self):
        self.assertEqual(self.check_archive(), [])
        for options, message in [
            ({"activation_terms": False}, "Missing or incomplete activation license text"),
            ({"icu_terms": False}, "Missing or mismatched ICU4J license text"),
        ]:
            with self.subTest(options=options):
                self.assertIn(message, self.check_archive(**options))

    def test_runtime_threeten_attribution_and_terms_are_required(self):
        target = "META-INF/licenses/LICENSE.BSD-3-Clause.threeten-extra"
        runtime_license = (ROOT / "licenses/maven/LICENSE-runtime-native-addendum").read_text()
        terms = (ROOT / "licenses-binary/LICENSE.BSD-3-Clause.threeten-extra").read_text()
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "amoro-format-mixed-spark-runtime-3.5_2.12-fixture.jar"
            for main, embedded, expected in [
                (runtime_license, terms, False),
                (runtime_license, "", True),
                ("", terms, True),
            ]:
                with zipfile.ZipFile(path, "w") as archive:
                    archive.writestr("META-INF/LICENSE", main)
                    archive.writestr("META-INF/NOTICE", "Apache Amoro")
                    archive.writestr("org/apache/amoro/shade/org/threeten/extra/chrono/HybridDate.class",
                                     b"fixture")
                    if embedded:
                        archive.writestr(target, embedded)
                self.assertEqual(any("ThreeTen-Extra" in i for i in check_jar(path)), expected)

    def test_fat_jar_rejects_only_unscoped_license_and_notice_files(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "amoro-format-mixed-flink-runtime-1.18-fixture.jar"
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("META-INF/LICENSE", "Amoro LICENSE")
                archive.writestr("META-INF/NOTICE", "Amoro NOTICE")
                archive.writestr("META-INF/LICENSE.md", "Ambiguous license")
                archive.writestr("META-INF/dependency-notices/example/NOTICE.txt", "Upstream notice")
            self.assertEqual([i for i in check_jar(path) if "Unscoped" in i],
                             ["Unscoped third-party declaration: META-INF/LICENSE.md"])

    def test_fat_snappy_actual_producer_version_is_checked(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "fixture.jar"
            for version in ["1.1.10.4", "1.1.10.5"]:
                with zipfile.ZipFile(path, "w") as archive:
                    archive.writestr("META-INF/LICENSE", (ROOT / "LICENSE").read_text() +
                                     "\norg.xerial.snappy:snappy-java:" + version +
                                     "\nMETA-INF/licenses/LICENSE.snappy-java")
                    archive.writestr("META-INF/NOTICE", "Snappy Java " + version + " upstream NOTICE")
                    archive.writestr("META-INF/licenses/LICENSE.snappy-java",
                                     (ROOT / "licenses/maven/fat-jar/LICENSE.snappy-java").read_bytes())
                    archive.writestr("org/xerial/snappy/native/Linux/x86_64/libsnappyjava.so", b"fixture")
                issues = check_jar(path)
                self.assertEqual(any("Snappy" in i for i in issues), version == "1.1.10.5")

    def test_independent_runtime_notice_is_checked(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "runtime.jar"
            for version in ["3.9.1", "3.1.1"]:
                with zipfile.ZipFile(path, "w") as archive:
                    archive.writestr("META-INF/LICENSE", (ROOT / "LICENSE").read_bytes())
                    archive.writestr("META-INF/NOTICE", "org.apache.zookeeper:zookeeper:" + version)
                    archive.writestr("shade/org/apache/zookeeper/version/Info.class", b"fixture")
                issues = check_jar(path)
                self.assertEqual(any("ZooKeeper" in i for i in issues), version == "3.1.1")

    def test_zookeeper_wrong_notice_version_is_rejected(self):
        notice = (ROOT / "NOTICE-binary").read_text().replace(
            "org.apache.zookeeper:zookeeper:3.9.1", "org.apache.zookeeper:zookeeper:3.1.1")
        self.assertTrue(any("ZooKeeper" in i for i in self.check_archive(notice=notice)))


if __name__ == "__main__":
    unittest.main()
