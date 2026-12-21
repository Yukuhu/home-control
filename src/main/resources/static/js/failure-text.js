// What to tell someone about a request the server refused. A reason meant for them comes as plain text; anything else,
// such as a crash's JSON or a proxy's error page, says nothing to them, so they get a sentence of ours instead.
export function failureText(contentType, body, otherwise = "Home Control could not do that. Try again in a moment.") {
    return contentType?.startsWith("text/plain") && body.trim() ? body : otherwise;
}

/** The same for a request htmx made. */
export function xhrFailureText(xhr, otherwise) {
    return failureText(xhr.getResponseHeader("Content-Type"), xhr.responseText, otherwise);
}
