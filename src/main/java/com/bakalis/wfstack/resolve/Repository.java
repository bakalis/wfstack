package com.bakalis.wfstack.resolve;

/** A repository to read from. The URL ends in /; the credentials are null for anonymous access. */
record Repository(String url, Credentials credentials) {}
