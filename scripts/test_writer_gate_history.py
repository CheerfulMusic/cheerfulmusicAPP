"""Optional byte-for-byte compilation against the privately retained writer source; never contacts a database."""
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import unittest

import test_stability_gates as fixtures

spec = importlib.util.spec_from_file_location('writer_builder', Path(__file__).parent/'singer-writer-gate/build.py')
builder = importlib.util.module_from_spec(spec)
spec.loader.exec_module(builder)


@unittest.skipUnless(os.environ.get('QF_TEST_WRITER_GATE_SOURCE') and os.environ.get('QF_TEST_JAVAC'),
                     'Requires privately retained registered source and the matching Java 17 compiler')
class WriterGateHistoryTest(unittest.TestCase):
    def test_actual_generated_guard_accepts_only_exact_v87_and_v91_histories(self):
        fixture = fixtures.GateTests(); fixture.setUp(); self.addCleanup(fixture.doCleanups)
        javac = Path(os.environ['QF_TEST_JAVAC'])
        source = Path(os.environ['QF_TEST_WRITER_GATE_SOURCE'])
        output = fixture.root/'guard'
        jar = fixture.jar()
        artifact = builder.inspect_artifact(jar)
        history = builder.us_release_history(jar, artifact, first_version=1)
        builder.build(javac, source, jar, output)
        record = json.loads((output/'build.json').read_text())
        self.assertEqual(('87','91'), (record['baselineVersion'], record['targetVersion']))
        self.assertEqual('2fd00ff7d9e3b1a769d15aeff0d42fbedc4126fd1032f8646f5badcb4ca28b25', record['newGuardSha256'])
        self.assertEqual('ee452fe77a0e6f3f97a26e82d1c87564dc81ef8804d3bab2ca0e644cb5ef5f56', record['manifestSha256'])
        self.assertEqual({k:v for k,v in builder.V87_REGISTERED.items() if k.endswith('.class')},record['reproducedProductionClasses'])
        probe = output/'GuardHistoryProbe.java'
        probe.write_text(r'''
import java.lang.reflect.*;
import java.sql.*;
import java.nio.file.*;
import java.util.*;
public class GuardHistoryProbe {
 static Method check;
 static void run(List<String[]> rows, boolean expected) throws Exception {
  int[] index={-1};
  var result=(ResultSet)Proxy.newProxyInstance(GuardHistoryProbe.class.getClassLoader(),new Class<?>[]{ResultSet.class},(p,m,a)->{
   if(m.getName().equals("next"))return ++index[0]<rows.size();
   if(m.getName().equals("getString"))return rows.get(index[0])[(Integer)a[0]-1];
   if(m.getName().equals("getBoolean"))return Boolean.parseBoolean(rows.get(index[0])[(Integer)a[0]-1]);
   return null;
  });
  var statement=(Statement)Proxy.newProxyInstance(GuardHistoryProbe.class.getClassLoader(),new Class<?>[]{Statement.class},(p,m,a)->result);
  boolean accepted=true;
  try {check.invoke(null,statement);}catch(InvocationTargetException refused){accepted=false;}
  if(accepted!=expected)throw new AssertionError("Unexpected history acceptance: size="+rows.size());
 }
 public static void main(String[] args)throws Exception {
  check=Class.forName("FinalWriterJdbcGate").getDeclaredMethod("checkReleaseHistory",Statement.class);check.setAccessible(true);
  var rows=new ArrayList<String[]>();for(String line:Files.readAllLines(Path.of(args[0])))rows.add(line.split("\t"));
  run(rows.subList(0,87),true);run(rows,true);
  for(int length:new int[]{0,86,88,89,90})run(rows.subList(0,length),false);
  var missing=new ArrayList<>(rows);missing.remove(3);run(missing,false);
  for(int column:new int[]{0,1,2,3,4}) {
   var corrupt=new ArrayList<>(rows);var last=corrupt.get(90).clone();last[column]=column==4?"false":"wrong";corrupt.set(90,last);run(corrupt,false);
  }
  var extra=new ArrayList<>(rows);extra.add(new String[]{"92","V92__unknown.sql","0","SQL","true"});run(extra,false);
  System.out.println("14 schema-history cases passed; no real database or provider used");
 }
}
''', encoding='utf-8')
        rows = output/'history.tsv'
        rows.write_text(''.join(f"{r['version']}\t{r['script']}\t{r['checksum']}\tSQL\ttrue\n" for r in history),encoding='utf-8')
        subprocess.run([str(javac),'--release','17','-d',str(output),str(probe)],check=True,capture_output=True)
        result = subprocess.run([str(javac.with_name('java.exe' if os.name=='nt' else 'java')),'-cp',str(output),'GuardHistoryProbe',str(rows)],
                                capture_output=True,text=True)
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        self.assertIn('14 schema-history cases passed',result.stdout)
