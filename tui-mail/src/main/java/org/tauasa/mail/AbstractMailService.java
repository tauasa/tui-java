/*
 * Copyright 2012, 2026 Tauasa Timoteo
 * 
 * Permission is hereby granted, free of charge, to any person 
 * obtaining a copy of this software and associated documentation 
 * files (the “Software”), to deal in the Software without restriction,
 * including without limitation the rights to use, copy, modify, merge, 
 * publish, distribute, sublicense, and/or sell copies of the Software,
 * and to permit persons to whom the Software is furnished to do so, 
 * subject to the following conditions:
 * 
 * The above copyright notice and this permission notice shall be 
 * included in all copies or substantial portions of the Software.
 * 
 * THE SOFTWARE IS PROVIDED “AS IS”, WITHOUT WARRANTY OF ANY KIND, 
 * EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES 
 * OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NON-
 * INFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS 
 * BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN 
 * AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF 
 * OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS 
 * IN THE SOFTWARE.
 */
package org.tauasa.mail;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import javax.mail.Address;
import javax.mail.Message;
import javax.mail.MessagingException;
import javax.mail.SendFailedException;
import javax.mail.Session;
import javax.mail.Transport;
import javax.mail.event.TransportEvent;
import javax.mail.event.TransportListener;
import javax.mail.internet.AddressException;
import javax.mail.internet.InternetAddress;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tauasa.commons.util.Utils;

/** 
 * Abstract and thread-safe {@link IMailService} implementation that stores a JavaMail {@link Session}
 * in a {@link ThreadLocal} attribute.
 * <p>
 * The {@code sendMail} methods send on the calling thread and throw if sending fails. The
 * {@code sendMailAsync} methods send on a small pool of background threads, at most
 * {@link #ASYNC_THREADS} at a time, and report the outcome through the returned future.
 *
 * @author Tauasa Timoteo
 * 
 */
public abstract class AbstractMailService implements IMailService {

	private static final Logger logger = LoggerFactory.getLogger(AbstractMailService.class);

	/** The most emails one service sends at the same time from {@code sendMailAsync} */
	public static final int ASYNC_THREADS = 4;

	private static final AtomicInteger THREAD_COUNT = new AtomicInteger();

	/** Per service, so two services never share a session, a server or credentials */
	private final ThreadLocal<Session> sessionLocal = new ThreadLocal<>();

	/** Created on the first async send, shut down by {@link #close()} */
	private ExecutorService executor;

	public AbstractMailService() {

	}

	
	/**
	 * Releases the calling thread's session, and shuts down the async send threads once the
	 * emails they already hold are sent. A later {@code sendMailAsync} starts new ones.
	 */
    @Override
	public void close(){
		if(logger.isDebugEnabled()){
			logger.debug("Releasing ThreadLocal resources");
		}
		sessionLocal.remove();
		synchronized(this){
			if(executor!=null){
				executor.shutdown();
				executor = null;
			}
		}
	}

	protected Session getLocalSession()throws MessagingException{
		Session session = sessionLocal.get();
		if(session==null){
			if(logger.isDebugEnabled()){
				logger.debug("Creating new mail session");
			}
			session = createSession();
			sessionLocal.set(session);
		}
		return session;
	}

	/**
	 * Creates a JavaMail {@link Session}
	 * */
	public abstract Session createSession()throws MessagingException;
	
	static class EmailResultListener implements TransportListener{

		@Override
		public void messageDelivered(TransportEvent event) {
			try{
				int validSentCount = 0;
				if(event.getValidSentAddresses()!=null){
					validSentCount = event.getValidSentAddresses().length;
				}
				logger.info("Email \""+event.getMessage().getSubject()+"\" - delivered to "+validSentCount+" valid recipients");
			}catch(Exception e){
				logger.error("Error processing email delivery event", e);
			}
		}

		@Override
		public void messageNotDelivered(TransportEvent event) {
			try{
				logger.info("Email \""+event.getMessage().getSubject()+"\" - not delivered");
			}catch(Exception e){
				logger.error("Error processing email delivery event", e);
			}
		}

		@Override
		public void messagePartiallyDelivered(TransportEvent event) {
			try{
				int validSentCount = 0;
				if(event.getValidSentAddresses()!=null){
					validSentCount = event.getValidSentAddresses().length;
				}
				int validUnsentCount = 0;
				if(event.getValidUnsentAddresses()!=null){
					validUnsentCount = event.getValidUnsentAddresses().length;
				}
				logger.info("Email \""+event.getMessage().getSubject()+"\" - delivered to "+validSentCount+" valid recipients, NOT delivered to "+validUnsentCount+" valid recipients");
			}catch(Exception e){
				logger.error("Error processing email delivery event", e);
			}
		}
		
	}

	@Override
	public void sendMail(EmailMessage email) throws MessagingException {
		if(email==null){
			throw new IllegalArgumentException("Email is null");
		}
		if(logger.isDebugEnabled()){
			logger.debug(String.format("Sending email from %s [Subject: %s] ", email.getFrom(), email.getSubject()));
		}
		Session session = getLocalSession();
		Message msg = email.toMessage(session);
		deliver(session, msg, msg.getAllRecipients());
	}
	
	@Override
	public void sendMail(List<String> recipients, EmailMessage template)throws MessagingException{
		checkTemplate(recipients, template);
		if(logger.isDebugEnabled()){
			logger.debug(String.format("Sending email to %d recipients", recipients.size()));
		}
		Session session = getLocalSession();
		Message msg = template.toMessage(session);
		deliver(session, msg, toAddressArray(recipients));
	}

	/**
	 * Sends the email on a background thread. Building the message happens on the calling
	 * thread, so a bad address or header throws here; a failure while sending completes the
	 * returned future exceptionally with the {@link MessagingException}.
	 */
	public CompletableFuture<Void> sendMailAsync(EmailMessage email) throws MessagingException {
		if(email==null){
			throw new IllegalArgumentException("Email is null");
		}
		Session session = getLocalSession();
		Message msg = email.toMessage(session);
		Address[] to = msg.getAllRecipients();
		String what = String.format("from %s [Subject: %s]", email.getFrom(), email.getSubject());
		return submit(session, msg, to, what);
	}

	/**
	 * Sends one copy of the template to the recipients on a background thread, the same way
	 * as {@link #sendMailAsync(EmailMessage)}.
	 */
	public CompletableFuture<Void> sendMailAsync(List<String> recipients, EmailMessage template) throws MessagingException {
		checkTemplate(recipients, template);
		Session session = getLocalSession();
		Message msg = template.toMessage(session);
		Address[] to = toAddressArray(recipients);
		String what = String.format("to %d recipients", recipients.size());
		return submit(session, msg, to, what);
	}

	private CompletableFuture<Void> submit(Session session, Message msg, Address[] to, String what){
		CompletableFuture<Void> result = new CompletableFuture<>();
		executor().execute(() -> {
			try{
				deliver(session, msg, to);
				result.complete(null);
			}catch(MessagingException | RuntimeException e){
				logger.error("Error sending email " + what, e);
				result.completeExceptionally(e);
			}
		});
		return result;
	}

	private synchronized ExecutorService executor(){
		if(executor==null){
			executor = Executors.newFixedThreadPool(ASYNC_THREADS, r -> {
				Thread t = new Thread(r, "tui-mail-send-" + THREAD_COUNT.incrementAndGet());
				t.setDaemon(true);
				return t;
			});
		}
		return executor;
	}

	/**
	 * Sends through one connected {@link Transport}, so the {@link EmailResultListener} on it
	 * hears the outcome. The static {@link Transport#send(Message)} opens a transport of its
	 * own, which a listener can't be added to.
	 */
	private static void deliver(Session session, Message msg, Address[] to) throws MessagingException {
		if(to==null || to.length==0){
			throw new SendFailedException("No recipient addresses");
		}
		msg.saveChanges();
		Transport trans = session.getTransport(to[0]);
		trans.addTransportListener(new EmailResultListener());
		trans.connect();
		try{
			trans.sendMessage(msg, to);
		}finally{
			trans.close();
		}
	}

	private static void checkTemplate(List<String> recipients, EmailMessage template){
		if(Utils.isEmpty(recipients)){
			throw new IllegalArgumentException("No recipients specified");
		}else if(template==null){
			throw new IllegalArgumentException("Email template is null");
		}
	}
	
	static Address[] toAddressArray(List<String> rcpts)throws AddressException{
		Address[] arr = new Address[rcpts.size()];
		for(int i=0;i<rcpts.size();i++){
			arr[i]= new InternetAddress(rcpts.get(i));
		}
		return arr;
	}

	@Override
	public void sendMail(EmailMessage[] emails) throws MessagingException {
		if(emails==null){
			return;
		}
		sendMail(Arrays.asList(emails));
	}

	@Override
	public void sendMail(List<EmailMessage> emails) throws MessagingException {
		if(emails==null){
			return;
		}

		if(logger.isDebugEnabled()){
			logger.debug(String.format("Sending %d emails", emails.size()));
		}

		for (EmailMessage e : emails) {
			sendMail(e);
		}

	}

}
