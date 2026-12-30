/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.amoro.server.terminal;

import org.apache.amoro.config.Configurations;
import org.apache.amoro.shade.guava32.com.google.common.collect.Lists;
import org.apache.amoro.table.TableMetaStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public class TestTerminalSessionContext {

  private final ThreadPoolExecutor executor =
      new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());

  @AfterEach
  public void shutdown() {
    executor.shutdownNow();
  }

  @Test
  public void testCommentLinesAreSkipped() throws Exception {
    assertStatements("SELECT 1\n\n-- comment\n# comment\nFROM t;", "SELECT 1 FROM t");
    assertStatements("SELECT 1;\n-- done", "SELECT 1");
    assertStatements("-- nothing to run");
  }

  @Test
  public void testStatementContinuesAfterTrailingComment() throws Exception {
    assertStatements(
        "DELETE FROM t -- old rows\nWHERE id = 1;", "DELETE FROM t -- old rows\nWHERE id = 1");
    assertStatements(
        "DELETE FROM t -- old rows;\nWHERE id = 1;", "DELETE FROM t -- old rows;\nWHERE id = 1");
    assertStatements("SELECT a, --first\nb\nFROM t;", "SELECT a, --first\nb FROM t");
    assertStatements("SELECT a,--first\nb;", "SELECT a,--first\nb");
    assertStatements("SELECT a--- first;\n, b;", "SELECT a--- first;\n, b");
    assertStatements("SELECT 'a; -- b',\n1;\nSELECT 2;", "SELECT 'a; -- b',\n1", "SELECT 2");
  }

  @Test
  public void testStatementEndsBeforeTrailingComment() throws Exception {
    assertStatements(
        "SELECT 1; -- it's first\nSELECT 2 ;--second\nSELECT\n3-- it's third\n; -- end",
        "SELECT 1",
        "SELECT 2 ",
        "SELECT 3-- it's third\n");
    assertStatements(
        "SELECT 'it\\'s' -- a\n, 2; -- b\nSELECT 3;", "SELECT 'it\\'s' -- a\n, 2", "SELECT 3");
    assertStatements("SELECT 1--- first\n;\n; -- empty", "SELECT 1--- first\n");
    assertStatements(
        "SELECT /* it's */ /* a; -- b */ 1; -- c\nSELECT 2;",
        "SELECT /* it's */ /* a; -- b */ 1",
        "SELECT 2");
  }

  @Test
  public void testLastStatementIsFollowedByComment() throws Exception {
    assertStatements("SELECT 1\n-- done", "SELECT 1");
    assertStatements("SELECT 1\n-- WHERE id = 1;", "SELECT 1");
    assertStatements("SELECT 1 -- done", "SELECT 1");
    assertStatements("SELECT 1;\nSELECT 2\n-- done\n", "SELECT 1", "SELECT 2 ");
    assertStatements("SELECT 1;\n-- done\n", "SELECT 1");
  }

  @Test
  public void testDoubleDashOutsideOfComment() throws Exception {
    assertStatements("SELECT ' -- a';\nSELECT 2;", "SELECT ' -- a'", "SELECT 2");
    assertStatements("SELECT ` -- a`, \" -- b\";", "SELECT ` -- a`, \" -- b\"");
    assertStatements(
        "SELECT /* it's; -- a */ 1;\nSELECT 2;", "SELECT /* it's; -- a */ 1", "SELECT 2");
    assertStatements("ADD JAR /tmp/a--b.jar;\nSELECT 2;", "ADD JAR /tmp/a--b.jar", "SELECT 2");
  }

  private void assertStatements(String script, String... expected) throws Exception {
    RecordingSession session = new RecordingSession();
    TerminalSessionContext context =
        new TerminalSessionContext(
            "test",
            TableMetaStore.EMPTY,
            executor,
            new RecordingFactory(session),
            new Configurations());
    context.submit("catalog", script, 10, true);
    // the only worker thread is free again once the script has been executed
    executor.submit(() -> {}).get(30, TimeUnit.SECONDS);
    Assertions.assertEquals(
        Arrays.asList(expected), Lists.newArrayList(session.statements), script);
  }

  private static class RecordingFactory implements TerminalSessionFactory {
    private final TerminalSession session;

    RecordingFactory(TerminalSession session) {
      this.session = session;
    }

    @Override
    public void initialize(Configurations properties) {}

    @Override
    public TerminalSession create(TableMetaStore metaStore, Configurations configuration) {
      return session;
    }
  }

  private static class RecordingSession implements TerminalSession {
    private final List<String> statements = Lists.newCopyOnWriteArrayList();

    @Override
    public Map<String, String> configs() {
      return Collections.emptyMap();
    }

    @Override
    public ResultSet executeStatement(String catalog, String statement) {
      statements.add(statement);
      return new SimpleResultSet(Collections.emptyList(), Collections.emptyList());
    }

    @Override
    public List<String> logs() {
      return Collections.emptyList();
    }

    @Override
    public boolean active() {
      return true;
    }

    @Override
    public void release() {}
  }
}
