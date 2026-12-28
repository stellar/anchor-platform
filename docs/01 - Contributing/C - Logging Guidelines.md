# Logging Guidelines

- [Logging Guidelines](#logging-guidelines)
    - [Don't Do](#dont-do)
  - [Logging Levels](#logging-levels)
    - [TRACE](#trace)
    - [DEBUG](#debug)
    - [INFO](#info)
    - [WARN](#warn)
    - [ERROR](#error)

### Don't Do

Regardless of the logging level, **NEVER** print any PII (Personally Identifiable Information) or any secret in your logs.

![no-giphy.gif](/docs/resources/img/no-giphy.gif)

Log through `org.stellar.anchor.util.Log`. When an object is passed as the `detail` argument, for example
`Log.debug("request:", request)`, it is written as JSON without the fields marked as `@PII` or `@Secret`. Mark every
field that holds personal data or a secret: `@PII` goes on the field or its getter, `@Secret` only on the getter. The
annotations have no effect on values placed in the message itself, as in `Log.debugF("customer={}", customer)`.

## Logging Levels

We follow SLF4J logging levels, which are `TRACE`, `DEBUG`, `INFO`, `WARN` and `ERROR`.

Here comes the guidelines of each logging level.

### TRACE
The most fine-grained information only used in rare cases where you need the full visibility of what is happening in your application and inside the third-party libraries that you use. You can expect the TRACE logging level to be very verbose. You can use it for example to annotate each step in the algorithm or each individual query with parameters in your code.

### DEBUG
Less granular compared to the TRACE level, but it is more than you will need in everyday use. The DEBUG log level should be used for information that may be needed for diagnosing issues and troubleshooting or when running application in the test environment for the purpose of making sure everything is running correctly

### INFO 
The standard log level indicating that something happened, the application entered a certain state, etc. For example, a controller of your authorization API may include an INFO log level with information on which user requested authorization if the authorization was successful or not. The information logged using the INFO log level should be purely informative and not looking into them on a regular basis shouldn’t result in missing any important information.

### WARN 
The log level that indicates that something unexpected happened in the application, a problem, or a situation that might disturb one of the processes. But that doesn’t mean that the application failed. The WARN level should be used in situations that are unexpected, but the code can continue the work. For example, a parsing error occurred that resulted in a certain document not being processed.

### ERROR
The log level that should be used when the application hits an issue preventing one or more functionalities from properly functioning. The ERROR log level can be used when one of the payment systems is not available, but there is still the option to check out the basket in the e-commerce application or when your social media logging option is not working for some reason. It can be used to log specific details of an error prior to returning a more generic and human-readable error response to the user
