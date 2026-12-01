# Running the tests

To run the test using IBM MQ, you need to accept the license from the official docker image for IBM MQ.

The tests use the image set by the `ibmmq.container.image` property of the root `pom.xml`. To view its license:

```bash
docker run --rm -e LICENSE=view "$(mvn -q help:evaluate -Dexpression=ibmmq.container.image -DforceStdout)"
```

If you accept the license and want to run the tests, use `-Dibm.mq.container.license=accept` property.
