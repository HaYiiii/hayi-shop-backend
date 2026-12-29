# Stand-in for the backend and web images in deploy/test/rollback-test.sh: busybox httpd on $PORT.
# READY=1 serves /actuator/health/readiness (a good version); READY=0 leaves it out (a broken one: smoke check fails).
FROM busybox:1.37@sha256:5b0da975d434fb4475a57a353c505122dffbe8b066b7414a3a4391e20bc41028
ARG READY=1
RUN mkdir -p /www/actuator/health && echo ok > /www/index.html \
	&& if [ "$READY" = 1 ]; then echo '{"status":"UP"}' > /www/actuator/health/readiness; fi
ENV PORT=8080
# The log line stands for personal data in a real backend log: the test checks it never reaches deploy.sh's output.
CMD ["sh", "-c", "echo stand-in-secret-log-line; exec httpd -f -p \"$PORT\" -h /www"]
