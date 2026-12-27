FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src src
RUN mvn -B package
FROM eclipse-temurin:21-jre
WORKDIR /app
RUN mkdir /data && chown 10001:10001 /data
COPY --from=build /build/target/tomato.jar /app/tomato.jar
ENV DB=/data/tomato HOST=0.0.0.0 PORT=3000
USER 10001:10001
EXPOSE 3000
ENTRYPOINT ["java","-jar","/app/tomato.jar"]
