package com.sftmaster;

import java.net.URI;
import java.util.ArrayList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Runs the same transaction races against the production schema and MySQL RR isolation. */
class PlatformMysqlConcurrencyIT extends PlatformConcurrencyTest {
 static MySQLContainer<?> mysql;
 static String localUrl;
 @BeforeAll static void startDatabase(){
  localUrl=System.getenv("SFT_TEST_MYSQL_URL");
  if(localUrl!=null&&!localUrl.isBlank()){
   assertTrue(localUrl.startsWith("jdbc:mysql://"),"local test URL must use standard MySQL JDBC syntax");
   var endpoint=URI.create(localUrl.substring("jdbc:".length()));
   assertEquals("127.0.0.1",endpoint.getHost(),"local tests may only connect to an isolated loopback server");
   assertNull(endpoint.getUserInfo(),"put test credentials in dedicated environment variables");
   assertTrue(endpoint.getPath().matches("/sft_test_[A-Za-z0-9_]+"),"local tests require a dedicated sft_test_ database");
   return;
  }
  assumeTrue(DockerClientFactory.instance().isDockerAvailable(),"Docker is unavailable and no isolated SFT_TEST_MYSQL_URL was provided");
  mysql=new MySQLContainer<>("mysql:8.4").withDatabaseName("sft_master").withUsername("sft").withPassword("test-only-password");
  mysql.start();
 }
 @AfterAll static void stopContainer(){if(mysql!=null)mysql.stop();}

 @BeforeEach @Override void setup() throws Exception {
  var datasource=localUrl!=null&&!localUrl.isBlank()
   ?new DriverManagerDataSource(localUrl,System.getenv().getOrDefault("SFT_TEST_MYSQL_USER","root"),System.getenv().getOrDefault("SFT_TEST_MYSQL_PASSWORD",""))
   :new DriverManagerDataSource(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword());
  new JdbcTemplate(datasource).execute((ConnectionCallback<Void>) connection->{
   try(var statement=connection.createStatement()){
    statement.execute("SET FOREIGN_KEY_CHECKS=0");
    var tables=new ArrayList<String>();try(var result=statement.executeQuery("SHOW TABLES")){while(result.next())tables.add(result.getString(1));}
    for(String table:tables)statement.execute("DROP TABLE `"+table+"`");
    statement.execute("SET FOREIGN_KEY_CHECKS=1");
   }
   return null;
  });
  initialize(datasource,true);
 }
 @AfterEach @Override void closeDatabase(){} // Container lifecycle owns the server.
}
