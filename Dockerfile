FROM eclipse-temurin:25-jre
COPY --chown=10001:10001 target/ai-trader-1.0.jar /app.jar
USER 10001:10001
ENTRYPOINT ["java","-Xms32m","-Xmx192m","-XX:+UseSerialGC","-jar","/app.jar"]
